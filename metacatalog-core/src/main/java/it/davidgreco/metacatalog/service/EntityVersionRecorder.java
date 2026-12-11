package it.davidgreco.metacatalog.service;

import static it.davidgreco.metacatalog.entity.RelationType.DEPENDS_ON;
import static it.davidgreco.metacatalog.entity.RelationType.HAS_PART;
import static it.davidgreco.metacatalog.entity.RelationType.IS_MAPPED_BY;
import static it.davidgreco.metacatalog.entity.RelationType.IS_PART_OF;
import static it.davidgreco.metacatalog.entity.RelationType.MAPPED_TO;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.davidgreco.metacatalog.entity.BuiltInCapability;
import it.davidgreco.metacatalog.entity.BuiltInTraits;
import it.davidgreco.metacatalog.entity.Entity;
import it.davidgreco.metacatalog.entity.EntityLifeCycleEvent;
import it.davidgreco.metacatalog.entity.EntityRelationship;
import it.davidgreco.metacatalog.entity.EntityTypeVersion;
import it.davidgreco.metacatalog.entity.EntityVersion;
import it.davidgreco.metacatalog.entity.MappingEntityRelationship;
import it.davidgreco.metacatalog.entity.RelationType;
import it.davidgreco.metacatalog.repository.EntityLifeCycleEventRepository;
import it.davidgreco.metacatalog.repository.EntityRelationshipRepository;
import it.davidgreco.metacatalog.repository.EntityRepository;
import it.davidgreco.metacatalog.repository.EntityVersionRepository;
import it.davidgreco.metacatalog.repository.MappingEntityRelationshipRepository;
import it.davidgreco.metacatalog.repository.MappingEntityTypeRelationshipRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jgrapht.graph.DefaultDirectedGraph;
import org.jgrapht.graph.DefaultEdge;
import org.jgrapht.traverse.TopologicalOrderIterator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Records the version history of entities whose type carries the built-in {@link
 * BuiltInTraits#VERSIONABLE} trait, directly or through inheritance.
 *
 * <p>Every path that changes an entity calls this: {@link EntityServiceImpl} for user and internal
 * writes and for links, {@link MappedEntityService} for derived entities. Keeping the rules here
 * means no write path can version differently from another.
 *
 * <p>The rules:
 *
 * <ul>
 *   <li>The live type decides, not the type version the entity is pinned to. A type that gains the
 *       trait starts versioning its existing instances, and one that loses it stops.
 *   <li>Every version has a snapshot, the current one included, so the latest snapshot always
 *       equals the live entity apart from any capability run results ({@link
 *       BuiltInCapability#runFields()}).
 *   <li>A change that leaves the recorded state as it was — including any write limited to {@link
 *       BuiltInCapability#runFields()}, such as provisioning, unprovisioning, authorizing or
 *       rejecting an aggregate — records nothing, and run fields are omitted from recorded
 *       snapshots.
 *   <li>An entity outside the aggregate model is versioned on each write. The first versioned write
 *       to one with no history yet, because its type gained the trait after it was created, first
 *       records the state before the write.
 *   <li>An aggregate root is versioned as a whole — itself, its {@code HAS_PART} tree, the {@code
 *       DEPENDS_ON} links and the entities derived from any of them through {@code MAPPED_TO} —
 *       once per transaction, when the transaction commits. Building or changing an aggregate takes
 *       many operations, and a version per operation would record each half-built state in between.
 *       Its parts are never versionable themselves ({@link
 *       ServiceUtils#checkVersionableOnlyOnAggregateRoots}): their changes are versions of the
 *       root, and so are non-run writes to their derived entities, except the mapping updater's own
 *       deriving and re-deriving ({@link #recordDerived}).
 *   <li>Once a version of an aggregate root is committed, the versions it superseded are frozen
 *       into runnable copies by {@link FrozenVersionService}. Nothing about a frozen copy is ever
 *       recorded: the run results it accepts are not versions of anything.
 * </ul>
 */
@Slf4j
@RequiredArgsConstructor
public class EntityVersionRecorder {

  private static final Set<String> RUN_FIELDS = BuiltInCapability.runFields();

  /**
   * Compares JSON leaves by value, so that {@code 1.0} (a floating-point node) equals {@code 1} (an
   * integer node), as it does in {@code jsonb}. Without it, re-writing a number in a different
   * notation would record a version although the stored value is unchanged.
   */
  static final Comparator<JsonNode> BY_VALUE =
      (a, b) -> {
        if (a.equals(b)) return 0;
        if (a.isNumber() && b.isNumber()) return a.decimalValue().compareTo(b.decimalValue());
        return 1;
      };

  private final EntityRepository entityRepository;

  private final EntityVersionRepository entityVersionRepository;

  private final EntityRelationshipRepository entityRelationshipRepository;

  private final MappingEntityRelationshipRepository mappingEntityRelationshipRepository;

  private final MappingEntityTypeRelationshipRepository mappingEntityTypeRelationshipRepository;

  private final EntityLifeCycleEventRepository entityLifeCycleEventRepository;

  private final EntityManager entityManager;

  /**
   * Freezes the versions a newly recorded one supersedes. Looked up lazily: the freezing derives
   * entities through {@link MappedEntityService}, which records through this class.
   */
  private final ObjectProvider<FrozenVersionService> frozenVersionService;

  /**
   * Records version 1 of a newly saved entity, if its type is versionable. A versionable aggregate
   * root is recorded when the transaction commits instead, once its parts are in place.
   *
   * @param entity the entity, already passed to {@code save}
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void recordCreated(Entity entity) {
    if (entity.isFrozen()) return;
    if (isAggregateRoot(entity)) {
      if (isVersionable(entity)) {
        stampVersionOnEntity(entity, 1);
        recordAtCommit(entity.getId());
      }
      return;
    }
    if (!isVersionable(entity)) return;
    append(entity, null, 0, entity.getValues(), entity.getEntityTypeVersion(), null, true);
    log.info("Recorded version 1 of entity with id {}", entity.getId());
  }

  /**
   * Records the state an entity has just been written to, if it is versionable — or, if it belongs
   * to a versionable aggregate, records the aggregate when the transaction commits.
   *
   * <p>For an entity outside the aggregate model this takes a row lock on it first, so concurrent
   * writers number their snapshots one after the other. The latest snapshot is then read from the
   * database rather than from the managed entity, which may have been loaded before another writer
   * committed. The previous values are used only to backfill an entity that has no history yet.
   *
   * @param entity the entity, holding its new values and pin
   * @param previousValues the values before the write
   * @param previousPin the type version the entity was pinned to before the write
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void recordUpdated(Entity entity, JsonNode previousValues, EntityTypeVersion previousPin) {
    // A frozen copy is a past version: the run results it accepts are not a new one.
    if (entity.isFrozen()) return;
    // Run results (provisioning/authorization statuses, results and effective grants) are
    // operational outcomes rather than authored edits, so a write limited to them — or leaving
    // everything else unchanged — records no version of the entity or its aggregate.
    if (sameState(previousValues, previousPin, entity)) {
      restoreVersionOnEntity(entity);
      return;
    }
    aggregateChanged(entity);
    recordOwnVersion(entity, previousValues, previousPin);
  }

  /**
   * Records a write the mapping updater made to an entity it derives: the entity's own history as
   * for any write, but not a version of the aggregate it was derived into.
   *
   * <p>Deriving is a consequence of a change already recorded — the source's — and happens in a
   * transaction of its own a moment later, so counting it would add a version per derived entity
   * after every change, each recording nothing anyone did. The derived entity is still part of the
   * aggregate: the next version taken for any other reason records it as it then is.
   *
   * @param entity the derived entity, holding its new values and pin
   * @param previousValues the values before the write
   * @param previousPin the type version the entity was pinned to before the write
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void recordDerived(Entity entity, JsonNode previousValues, EntityTypeVersion previousPin) {
    if (entity.isFrozen()) return;
    if (isAggregateRoot(entity)) {
      if (isVersionable(entity)) recordAtCommit(entity.getId());
      return;
    }
    recordOwnVersion(entity, previousValues, previousPin);
  }

  private void recordOwnVersion(
      Entity entity, JsonNode previousValues, EntityTypeVersion previousPin) {
    if (isAggregateRoot(entity) || !isVersionable(entity)) return;
    entityRepository.findByIdForUpdate(entity.getId());
    var latest = entityVersionRepository.findFirstByEntityIdOrderByVersionDesc(entity.getId());
    if (latest.isPresent()) {
      var last = latest.get();
      if (sameState(last.getValues(), last.getEntityTypeVersion(), entity)) {
        restoreVersionOnEntity(entity);
        return;
      }
      append(
          entity,
          last.getId(),
          last.getVersion(),
          entity.getValues(),
          entity.getEntityTypeVersion(),
          null,
          true);
    } else {
      if (sameState(previousValues, previousPin, entity)) return;
      var before = append(entity, null, 0, previousValues, previousPin, null, false);
      append(
          entity, before.getId(), 1, entity.getValues(), entity.getEntityTypeVersion(), null, true);
    }
    log.info("Recorded version {} of entity with id {}", entity.getVersion(), entity.getId());
  }

  /**
   * Notes that the given entities changed in a way that changes the aggregates they belong to — a
   * write, or a link added or about to be removed — so every versionable aggregate root at or above
   * them is recorded when the transaction commits.
   *
   * <p>Call it for a removal <em>before</em> the relationship rows go: the walk up to the root
   * follows {@code IS_PART_OF}, and a part already detached would no longer reach it.
   *
   * @param members the entities that changed
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void aggregateChanged(Entity... members) {
    for (var member : members)
      for (var root : versionableRootsAtOrAbove(member)) recordAtCommit(root.getId());
  }

  private List<Entity> versionableRootsAtOrAbove(Entity member) {
    var roots = new ArrayList<Entity>();
    var seen = new HashSet<String>();
    var pending = new ArrayDeque<>(List.of(member));
    while (!pending.isEmpty()) {
      var current = pending.poll();
      // A frozen copy's root is a versionable root too, and must never be versioned.
      if (!seen.add(current.getId()) || current.isFrozen()) continue;
      var traits = ServiceUtils.traitNamesOf(current.getEntityType());
      if (traits.contains(BuiltInTraits.AGGREGATE)
          && !traits.contains(BuiltInTraits.AGGREGATE_ELEMENT)) {
        if (traits.contains(BuiltInTraits.VERSIONABLE)) roots.add(current);
        continue;
      }
      // A derived entity belongs to the aggregate of the entity it was derived from.
      for (var rel :
          mappingEntityRelationshipRepository.findBySourceAndRelationType(current, IS_MAPPED_BY))
        pending.add(rel.getTarget());
      // Only an AggregateElement carrier can be a part, so anything else has no parent to climb to.
      if (!traits.contains(BuiltInTraits.AGGREGATE_ELEMENT)) continue;
      for (var rel : entityRelationshipRepository.findBySourceAndRelationType(current, IS_PART_OF))
        pending.add(rel.getTarget());
    }
    return roots;
  }

  /**
   * Adds a root to this transaction's set of aggregates to record at commit.
   *
   * <p>The set lives in a {@link TransactionSynchronization} rather than a bound resource: Spring
   * suspends synchronizations with their transaction, so a {@code REQUIRES_NEW} transaction opened
   * inside this one (the mapping updater does that) gets a set of its own and records at its own
   * commit, instead of adding to an outer set that may never commit.
   */
  private void recordAtCommit(String rootId) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      recordAggregate(rootId);
      return;
    }
    for (var synchronization : TransactionSynchronizationManager.getSynchronizations())
      if (synchronization instanceof AggregatesToRecord pending && pending.owner() == this) {
        pending.rootIds().add(rootId);
        return;
      }
    var pending =
        new AggregatesToRecord(this, new LinkedHashSet<>(List.of(rootId)), new LinkedHashSet<>());
    TransactionSynchronizationManager.registerSynchronization(pending);
  }

  /**
   * The aggregates one transaction changed, recorded just before it commits; and those that got a
   * new version, whose superseded versions are frozen once it has.
   */
  private record AggregatesToRecord(
      EntityVersionRecorder owner, Set<String> rootIds, Set<String> superseding)
      implements TransactionSynchronization {
    @Override
    public void beforeCommit(boolean readOnly) {
      for (var rootId : List.copyOf(rootIds))
        if (owner.recordAggregate(rootId)) superseding.add(rootId);
    }

    /**
     * Freezes in transactions of its own, after the commit: a copy is derived through path
     * resolution, which is transactional and fails by marking the transaction it joins for
     * rollback, and a past version that cannot be derived must not undo the change that superseded
     * it. After completion rather than after commit because Spring logs what fails here instead of
     * handing it to a caller whose change is already committed.
     */
    @Override
    public void afterCompletion(int status) {
      if (status != STATUS_COMMITTED) return;
      for (var rootId : superseding)
        owner.frozenVersionService.ifAvailable(service -> service.freezePastVersions(rootId));
    }
  }

  /**
   * Records the next version of an aggregate root, unless the aggregate is as last recorded.
   *
   * <p>Runs inside the committing transaction, so the version commits or rolls back with the
   * changes it records. The pending changes are flushed first and the root is then re-read under a
   * row lock, which orders concurrent recordings of the same aggregate and gives a fresh root: the
   * managed copy may predate another writer's commit, and saving it with the new version number
   * would write its stale values back over that commit.
   *
   * @return whether a version was recorded that supersedes an earlier one
   */
  private boolean recordAggregate(String rootId) {
    entityManager.flush();
    var root = entityManager.find(Entity.class, rootId);
    if (root == null) return false; // deleted in this same transaction, history and all
    entityManager.refresh(root, LockModeType.PESSIMISTIC_WRITE);
    if (root.isFrozen() || !isAggregateRoot(root) || !isVersionable(root)) return false;
    var tree = treeOf(root, new HashSet<>(), true);
    var latest = entityVersionRepository.findFirstByEntityIdOrderByVersionDesc(rootId);
    var rootPin = root.getEntityTypeVersion();
    if (latest.isPresent()
        && latest.get().getAggregate() != null
        && withoutNonAuthoredInTree(latest.get().getAggregate(), rootPin, true)
            .equals(BY_VALUE, withoutNonAuthoredInTree(tree, rootPin, true))) return false;
    var nextVersion = latest.map(EntityVersion::getVersion).orElse(0) + 1;
    if (admitsVersionField(rootPin) && tree.get("values") instanceof ObjectNode rootTreeValues) {
      rootTreeValues.put(BuiltInTraits.VERSION_FIELD, nextVersion);
    }
    append(
        root,
        latest.map(EntityVersion::getId).orElse(null),
        nextVersion - 1,
        root.getValues(),
        rootPin,
        tree,
        true);
    if (latest.isPresent()) {
      enqueueAggregateSourceUpdates(root);
    }
    entityManager.flush();
    log.info("Recorded version {} of aggregate with root id {}", root.getVersion(), rootId);
    return latest.isPresent();
  }

  /**
   * The aggregate below {@code member}: its values and pinned type version, the ids it depends on,
   * its parts, and the entities derived from it under {@code mapped} — kept apart from the parts
   * because they are not authored, and a reader of a past version needs to tell the two apart.
   * Everything is sorted by id so that an unchanged aggregate always produces the same tree and
   * compares equal to its last version.
   *
   * <p>Each part is refreshed before it is read, for the same reason the root is: an entity loaded
   * earlier in the transaction may predate another writer's commit.
   */
  private ObjectNode treeOf(Entity member, Set<String> path, boolean fresh) {
    if (!fresh) entityManager.refresh(member);
    var node = JsonNodeFactory.instance.objectNode();
    node.put("id", member.getId());
    node.put("entityType", member.getEntityType().getName());
    node.put("entityTypeVersionId", member.getEntityTypeVersion().getId());
    node.set("values", withoutRunFields(member.getValues()));
    var dependencies = node.arrayNode();
    targetsOf(member, DEPENDS_ON).forEach(target -> dependencies.add(target.getId()));
    if (!dependencies.isEmpty()) node.set("dependencies", dependencies);
    path.add(member.getId());
    var parts = node.arrayNode();
    for (var part : targetsOf(member, HAS_PART))
      // A part already on the path would be a containment cycle; link() refuses those, and the
      // guard keeps a corrupt one from recursing forever.
      if (!path.contains(part.getId())) parts.add(treeOf(part, path, false));
    var mapped = node.arrayNode();
    for (var derived : derivedFrom(member))
      if (!path.contains(derived.getId())) mapped.add(treeOf(derived, path, false));
    path.remove(member.getId());
    if (!parts.isEmpty()) node.set("parts", parts);
    if (!mapped.isEmpty()) node.set("mapped", mapped);
    return node;
  }

  private List<Entity> derivedFrom(Entity source) {
    return mappingEntityRelationshipRepository
        .findBySourceAndRelationType(source, MAPPED_TO)
        .stream()
        .map(MappingEntityRelationship::getTarget)
        .sorted(Comparator.comparing(Entity::getId))
        .toList();
  }

  private List<Entity> targetsOf(Entity source, RelationType type) {
    return entityRelationshipRepository.findBySourceAndRelationType(source, type).stream()
        .map(EntityRelationship::getTarget)
        .sorted(Comparator.comparing(Entity::getId))
        .toList();
  }

  private boolean isVersionable(Entity entity) {
    return ServiceUtils.implementsTrait(entity.getEntityType(), BuiltInTraits.VERSIONABLE);
  }

  private static boolean isAggregateRoot(Entity entity) {
    var traits = ServiceUtils.traitNamesOf(entity.getEntityType());
    return traits.contains(BuiltInTraits.AGGREGATE)
        && !traits.contains(BuiltInTraits.AGGREGATE_ELEMENT);
  }

  /**
   * Whether the given pinned type version declares {@link BuiltInTraits#VERSIONABLE}'s read-only
   * integer {@link BuiltInTraits#VERSION_FIELD} property (as opposed to an entity pinned before its
   * type became versionable, or a type whose own schema overrides {@code version} as an authored
   * field).
   */
  static boolean admitsVersionField(EntityTypeVersion pin) {
    if (pin == null || pin.getDerivedSchema() == null) return false;
    var property = pin.getDerivedSchema().path("properties").path(BuiltInTraits.VERSION_FIELD);
    return property.path("readOnly").asBoolean(false)
        && "integer".equals(property.path("type").asText());
  }

  private static JsonNode withVersion(JsonNode values, EntityTypeVersion pin, int version) {
    if (!(values instanceof ObjectNode object) || !admitsVersionField(pin)) return values;
    var copy = object.deepCopy();
    copy.put(BuiltInTraits.VERSION_FIELD, version);
    return copy;
  }

  private void stampVersionOnEntity(Entity entity, int version) {
    var stamped = withVersion(entity.getValues(), entity.getEntityTypeVersion(), version);
    if (!stamped.equals(entity.getValues())) {
      entity.setValues(stamped);
      entityRepository.save(entity);
    }
  }

  private void restoreVersionOnEntity(Entity entity) {
    if (entity.getVersion() != null) stampVersionOnEntity(entity, entity.getVersion());
  }

  private static boolean sameState(JsonNode values, EntityTypeVersion pin, Entity entity) {
    return pin.getId().equals(entity.getEntityTypeVersion().getId())
        && withoutNonAuthoredFields(values, pin)
            .equals(
                BY_VALUE,
                withoutNonAuthoredFields(entity.getValues(), entity.getEntityTypeVersion()));
  }

  private static JsonNode withoutRunFields(JsonNode values) {
    if (!(values instanceof ObjectNode object)) return values == null ? null : values.deepCopy();
    var copy = object.deepCopy();
    copy.remove(RUN_FIELDS);
    return copy;
  }

  private static JsonNode withoutNonAuthoredFields(JsonNode values, EntityTypeVersion pin) {
    if (!(values instanceof ObjectNode object)) return values == null ? null : values.deepCopy();
    var copy = object.deepCopy();
    copy.remove(RUN_FIELDS);
    if (admitsVersionField(pin)) copy.remove(BuiltInTraits.VERSION_FIELD);
    return copy;
  }

  /**
   * Strips server-managed fields from a recorded aggregate tree before comparing: capability run
   * fields at every depth (so legacy snapshots that included them still compare equal), plus the
   * root's read-only {@code version} field when its pinned schema carries {@code Versionable}'s
   * declaration.
   */
  private static JsonNode withoutNonAuthoredInTree(
      JsonNode node, EntityTypeVersion rootPin, boolean isRoot) {
    if (!(node instanceof ObjectNode object)) return node;
    var copy = object.deepCopy();
    if (copy.get("values") instanceof ObjectNode values) {
      values.remove(RUN_FIELDS);
      if (isRoot && admitsVersionField(rootPin)) values.remove(BuiltInTraits.VERSION_FIELD);
    }
    for (var children : List.of("parts", "mapped"))
      if (copy.get(children) instanceof ArrayNode array)
        for (var i = 0; i < array.size(); i++)
          array.set(i, withoutNonAuthoredInTree(array.get(i), rootPin, false));
    return copy;
  }

  /**
   * Schedules re-derivation for every mapping source in {@code root}'s aggregate, in dependency and
   * top-down containment order, once {@code root} has advanced to a new version.
   *
   * <p>Mappings on the root or on any part below it may read the root's {@code version} (directly
   * or through {@code HAS_PART{$}}), and {@link EntityServiceImpl#update} only emits an event for
   * the entity actually written — never for the root when only a part or a {@code DEPENDS_ON} link
   * changed, and never for a child part when the root itself is a mapping source. Replacing any
   * pending {@code SOURCE_UPDATED} events queued earlier in the transaction with this ordered batch
   * guarantees a container's derived resource updates to the new version before a child part's
   * mapping reads through it.
   */
  private void enqueueAggregateSourceUpdates(Entity root) {
    var members = new LinkedHashMap<String, Entity>();
    var pending = new ArrayDeque<>(List.of(root));
    while (!pending.isEmpty()) {
      var current = pending.poll();
      if (members.putIfAbsent(current.getId(), current) != null) continue;
      for (var part : targetsOf(current, HAS_PART)) pending.add(part);
    }
    var position = new HashMap<String, Integer>();
    members.keySet().forEach(id -> position.put(id, position.size()));
    var dependencies = new DefaultDirectedGraph<String, DefaultEdge>(DefaultEdge.class);
    members.keySet().forEach(dependencies::addVertex);
    for (var member : members.values())
      for (var target : targetsOf(member, DEPENDS_ON))
        if (members.containsKey(target.getId()))
          dependencies.addEdge(target.getId(), member.getId());
    var ordered = new ArrayList<String>();
    try {
      new TopologicalOrderIterator<>(dependencies, Comparator.comparing(position::get))
          .forEachRemaining(ordered::add);
    } catch (IllegalArgumentException cycle) {
      ordered.addAll(members.keySet());
    }
    var sources =
        ordered.stream()
            .map(members::get)
            .filter(
                member ->
                    ServiceUtils.isMappingSourceEntityType(
                        mappingEntityTypeRelationshipRepository, member.getEntityType()))
            .toList();
    if (sources.isEmpty()) return;
    var sourceIds = sources.stream().map(Entity::getId).toList();
    var alreadyQueued =
        entityLifeCycleEventRepository.findByEntityIdInAndEventTypeAndEventStatus(
            sourceIds,
            EntityLifeCycleEvent.ENTITY_SOURCE_UPDATED,
            EntityLifeCycleEvent.STATUS_PENDING);
    if (!alreadyQueued.isEmpty()) entityLifeCycleEventRepository.deleteAll(alreadyQueued);
    for (var source : sources) {
      entityLifeCycleEventRepository.save(
          new EntityLifeCycleEvent(
              source.getId(),
              source.getEntityType().getName(),
              EntityLifeCycleEvent.ENTITY_SOURCE_UPDATED,
              EntityLifeCycleEvent.STATUS_PENDING));
    }
  }

  private EntityVersion append(
      Entity entity,
      String previousId,
      int previousNumber,
      JsonNode values,
      EntityTypeVersion pin,
      JsonNode aggregate,
      boolean updateEntity) {
    var nextVersion = previousNumber + 1;
    var stampedValues = withVersion(values, pin, nextVersion);
    var snapshot = new EntityVersion();
    snapshot.setEntity(entity);
    snapshot.setVersion(nextVersion);
    // A copy without run results, because JsonNode is mutable and a snapshot records authored state
    // (plus the server-managed `version`) rather than operational run outcomes.
    snapshot.setValues(withoutRunFields(stampedValues));
    snapshot.setEntityTypeVersion(pin);
    snapshot.setPreviousVersionId(previousId);
    snapshot.setCreatedAt(Instant.now());
    snapshot.setAggregate(aggregate);
    entityVersionRepository.save(snapshot);
    entity.setVersion(nextVersion);
    if (updateEntity && !stampedValues.equals(entity.getValues())) {
      entity.setValues(stampedValues);
      entityRepository.save(entity);
    }
    return snapshot;
  }
}
