package it.davidgreco.metacatalog.service;

import static it.davidgreco.metacatalog.entity.RelationType.DEPENDS_ON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.davidgreco.metacatalog.entity.BuiltInTraits;
import it.davidgreco.metacatalog.entity.Entity;
import it.davidgreco.metacatalog.entity.EntityVersion;
import it.davidgreco.metacatalog.entity.MappingEntityTypeRelationship;
import it.davidgreco.metacatalog.entity.RelationType;
import it.davidgreco.metacatalog.repository.EntityRepository;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.awaitility.Durations;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;

/**
 * A past version of a {@link BuiltInTraits#VERSIONABLE} aggregate root is frozen into a real,
 * runnable copy — root, parts and re-derived mapped instances — that functions can run on and
 * nothing else can change; versions can be deleted one at a time or all at once.
 *
 * <p>The database is reset per class, not per test, so every test builds an aggregate of its own
 * from the model {@link #model()} creates once.
 */
@SpringBootTest
@Timeout(value = 5, unit = TimeUnit.MINUTES)
class FrozenVersionTests extends CommonServiceTestingSupport {

  private static final String NAME_SCHEMA =
      """
      { "type": "object", "properties": { "name": { "type": "string" } } }""";

  FrozenVersionTests(ApplicationContext applicationContext) {
    super(applicationContext);
  }

  private EntityService entityService() {
    return getApplicationContext().getBean(EntityService.class);
  }

  private EntityTypeService entityTypeService() {
    return getApplicationContext().getBean(EntityTypeService.class);
  }

  private AggregateService aggregateService() {
    return getApplicationContext().getBean(AggregateService.class);
  }

  private MappingService mappingService() {
    return getApplicationContext().getBean(MappingService.class);
  }

  private JsonNode json(String text) {
    try {
      return new ObjectMapper().readTree(text);
    } catch (Exception e) {
      throw new IllegalArgumentException(e);
    }
  }

  /**
   * A provisionable, versionable root; a mapped part whose derived resource is provisionable and is
   * derived through a path back to the root, so it can only be re-derived inside a copy whose links
   * were replicated; and a plain part depending on the mapped one.
   */
  private void model() {
    if (entityTypeService().exists("FvRoot")) return;
    var traits = getApplicationContext().getBean(TraitService.class);
    traits.create("FvPartTrait", Optional.empty(), Optional.of(BuiltInTraits.AGGREGATE_ELEMENT));
    traits.link("FvPartTrait", DEPENDS_ON, "FvPartTrait");
    entityTypeService()
        .create(
            "FvRoot",
            List.of(BuiltInTraits.PROVISIONABLE, BuiltInTraits.VERSIONABLE),
            Optional.empty(),
            NAME_SCHEMA);
    // An intermediate node, like the demo's output ports: an aggregate read includes the mapped
    // instances of Aggregate carriers only, and provisioning finds its resources through that read.
    entityTypeService()
        .create(
            "FvMapped",
            List.of(BuiltInTraits.AGGREGATE, "FvPartTrait"),
            Optional.empty(),
            NAME_SCHEMA);
    entityTypeService().create("FvPlain", List.of("FvPartTrait"), Optional.empty(), NAME_SCHEMA);
    entityTypeService()
        .create(
            "FvResource",
            List.of(BuiltInTraits.PROVISIONABLE_RESOURCE),
            Optional.empty(),
            """
            { "type": "object", "properties": { "label": { "type": "string" } } }""");
    mappingService()
        .create(
            "FvMapped",
            "FvResource",
            "{\"label\": \"#owner.getValue('$.name').asText() + '/' +"
                + " #source.getValue('$.name').asText()\"}",
            List.of(new MappingEntityTypeRelationship.EntityPathReference("owner", "HAS_PART{$}")));
  }

  /** Creates root(name) with a mapped part and a plain part depending on it, and its resource. */
  private AggregateService.Aggregate aggregate(String name) {
    model();
    var root = new Entity(entityTypeService().read("FvRoot"), json("{\"name\":\"" + name + "\"}"));
    var mapped = new Entity(entityTypeService().read("FvMapped"), json("{\"name\":\"m\"}"));
    var plain = new Entity(entityTypeService().read("FvPlain"), json("{\"name\":\"p\"}"));
    var aggregate =
        (AggregateService.Aggregate)
            aggregateService()
                .create(
                    new AggregateService.Aggregate(
                        root,
                        List.of(
                            new AggregateService.AggregateElement(mapped),
                            new AggregateService.AggregateElement(plain, List.of(mapped)))));
    awaitResource(name + "/m");
    return aggregate;
  }

  private Entity awaitResource(String label) {
    var query = "$ ? (@.label == \"" + label + "\")";
    Awaitility.await()
        .atMost(Durations.TEN_SECONDS)
        .until(() -> entityService().list("FvResource", query).size() == 1);
    return entityService().list("FvResource", query).getFirst();
  }

  private static String rootId(AggregateService.Aggregate aggregate) {
    return aggregate.entity().getId();
  }

  private static String mappedPartId(AggregateService.Aggregate aggregate) {
    return aggregate.elements().get(0).entity().getId();
  }

  private List<EntityVersion> versions(AggregateService.Aggregate aggregate) {
    return entityService().listVersions(rootId(aggregate));
  }

  /** Records v2 by renaming the mapped part, which freezes v1. */
  private String freezeFirstVersion(AggregateService.Aggregate aggregate) {
    entityService().update(mappedPartId(aggregate), "{\"name\":\"m2\"}");
    var first = versions(aggregate).getFirst();
    assertNotNull(first.getFrozenRootId(), "v1 is frozen once v2 is recorded");
    return first.getFrozenRootId();
  }

  /** Every entity of an aggregate read, at any depth, mapped instances included. */
  private static List<Entity> members(AggregateService.AggregatePart part) {
    var members = new java.util.ArrayList<Entity>();
    members.add(part.entity());
    if (part instanceof AggregateService.Aggregate aggregate)
      for (var element : aggregate.elements()) members.addAll(members(element));
    return members;
  }

  private Entity copyMember(String copyRootId, java.util.function.Predicate<Entity> which) {
    return members(aggregateService().read(copyRootId, true)).stream()
        .filter(which)
        .findFirst()
        .orElseThrow();
  }

  private static java.util.function.Predicate<Entity> named(String name) {
    return e -> e.getValues().path("name").asText().equals(name);
  }

  private static java.util.function.Predicate<Entity> ofType(String type) {
    return e -> e.getEntityType().getName().equals(type);
  }

  @Test
  void recordingANewVersionFreezesThePreviousOneIntoARunnableCopy() {
    var live = aggregate("frozen");
    var copyRootId = freezeFirstVersion(live);

    assertNull(versions(live).getLast().getFrozenRootId(), "the current version is the live one");
    var copyRoot = entityService().read(copyRootId);
    assertEquals(rootId(live), copyRoot.getFrozenVersionOf());
    assertEquals(1, copyRoot.getFrozenVersion());
    assertEquals(json("{\"name\":\"frozen\",\"version\":1}"), copyRoot.getValues());

    // The copy is a whole aggregate of its own: v1's parts, their link, and a resource re-derived
    // inside the copy (its label comes from the copy's root through the copy's HAS_PART link).
    var members = members(aggregateService().read(copyRootId, true));
    for (var member : members) {
      assertEquals(rootId(live), member.getFrozenVersionOf());
      assertEquals(1, member.getFrozenVersion());
    }
    var mappedCopy = copyMember(copyRootId, named("m"));
    var plainCopy = copyMember(copyRootId, named("p"));
    var resource = copyMember(copyRootId, ofType("FvResource"));
    assertEquals("frozen/m", resource.getValues().get("label").asText());
    assertEquals(
        List.of(mappedCopy.getId()),
        entityService().linked(plainCopy.getId(), DEPENDS_ON).stream().map(Entity::getId).toList());
  }

  /**
   * A mapping may read through a dependency on something outside the aggregate — a resource named
   * after the group its root belongs to. A copy must still be able to derive that resource, without
   * linking to the live group: it gets a frozen stand-in for the group, as it was when the copy was
   * made. Dropping the dependency, as a copy used to, left every such copy without resources and
   * with nothing to run a function on.
   */
  @Test
  void aCopyKeepsWhatItsMappingsReadThroughADependencyOutsideTheAggregate() {
    var traits = getApplicationContext().getBean(TraitService.class);
    traits.create("FvoGroup", Optional.empty(), Optional.empty());
    traits.create("FvoOwned", Optional.empty(), Optional.empty());
    traits.link("FvoOwned", DEPENDS_ON, "FvoGroup");
    traits.create("FvoPartTrait", Optional.empty(), Optional.of(BuiltInTraits.AGGREGATE_ELEMENT));
    entityTypeService().create("FvoGroupType", List.of("FvoGroup"), Optional.empty(), NAME_SCHEMA);
    entityTypeService()
        .create(
            "FvoRoot",
            List.of(BuiltInTraits.PROVISIONABLE, BuiltInTraits.VERSIONABLE, "FvoOwned"),
            Optional.empty(),
            NAME_SCHEMA);
    entityTypeService()
        .create(
            "FvoPart",
            List.of(BuiltInTraits.AGGREGATE, "FvoPartTrait"),
            Optional.empty(),
            NAME_SCHEMA);
    entityTypeService()
        .create(
            "FvoResource",
            List.of(BuiltInTraits.PROVISIONABLE_RESOURCE),
            Optional.empty(),
            """
            { "type": "object", "properties": { "label": { "type": "string" } } }""");
    mappingService()
        .create(
            "FvoPart",
            "FvoResource",
            "{\"label\": \"#group.getValue('$.name').asText() + '/' +"
                + " #source.getValue('$.name').asText()\"}",
            List.of(
                new MappingEntityTypeRelationship.EntityPathReference(
                    "group", "HAS_PART{$}/IS_REQUIRED_BY{$}")));

    var group = entityService().create("FvoGroupType", "{\"name\":\"g1\"}");
    var rootId =
        getApplicationContext()
            .getBean(BulkLoaderService.class)
            .bulkAggregateCreation(
                new java.io.ByteArrayInputStream(
                    """
                    entityType: FvoRoot
                    values: { name: owned }
                    dependsOn: ["%s"]
                    parts:
                      - entityType: FvoPart
                        values: { name: m }
                    """
                        .formatted(group.getId())
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)))
            .getFirst();
    var resources = "$ ? (@.label == \"g1/m\")";
    Awaitility.await()
        .atMost(Durations.TEN_SECONDS)
        .until(() -> entityService().list("FvoResource", resources).size() == 1);

    // v2 supersedes v1, which is frozen.
    entityService().update(rootId, "{\"name\":\"owned again\"}");
    var copyRootId = entityService().listVersions(rootId).getFirst().getFrozenRootId();
    assertNotNull(copyRootId, "v1 is frozen once v2 is recorded");

    var standIns = entityService().linked(copyRootId, DEPENDS_ON);
    assertEquals(1, standIns.size(), "the copy keeps its one dependency");
    var standIn = standIns.getFirst();
    assertFalse(group.getId().equals(standIn.getId()), "a copy never links to a live entity");
    assertEquals(rootId, standIn.getFrozenVersionOf());
    assertEquals(1, standIn.getFrozenVersion());
    assertEquals("FvoGroupType", standIn.getEntityType().getName());
    assertEquals(json("{\"name\":\"g1\"}"), standIn.getValues());
    assertEquals(
        List.of(rootId),
        entityService().linked(group.getId(), RelationType.IS_REQUIRED_BY).stream()
            .map(Entity::getId)
            .toList(),
        "the live group is depended on by the live root alone");

    // Which is what lets the copy derive its resource, and so be something to run a function on.
    assertEquals(
        "g1/m", copyMember(copyRootId, ofType("FvoResource")).getValues().get("label").asText());

    // The stand-in is the group as it was: what happens to the live one later does not reach it.
    entityService().update(group.getId(), "{\"name\":\"g2\"}");
    assertEquals(json("{\"name\":\"g1\"}"), entityService().read(standIn.getId()).getValues());

    // And it belongs to the copy: it goes with it, and the live group stays.
    aggregateService().delete(rootId);
    assertFalse(entityService().exists(standIn.getId()));
    assertTrue(entityService().exists(group.getId()));
  }

  @Test
  void runResultsRecordNoVersionAndLegacyStatusOnlyVersionsShareACopy() {
    var live = aggregate("shared");
    entityService()
        .updateValues(
            rootId(live),
            "{\"name\":\"shared\",\"provisioningStatus\":\"PROVISIONED\",\"provisioningResult\":\"ok\"}");
    entityService()
        .updateValues(
            rootId(live),
            "{\"name\":\"shared\",\"provisioningStatus\":\"UNPROVISIONED\",\"provisioningResult\":\"ok\"}");
    entityService().updateValues(rootId(live), "{\"name\":\"shared\"}");

    assertEquals(
        List.of(1),
        versions(live).stream().map(EntityVersion::getVersion).toList(),
        "run-field writes record no new version");

    // Re-populate provisioningStatus on the live root, then make a real edit so v1 is frozen: the
    // copy starts with no run results of its own.
    entityService()
        .updateValues(
            rootId(live),
            "{\"name\":\"shared\",\"provisioningStatus\":\"PROVISIONED\",\"provisioningResult\":\"ok\"}");
    var v1Copy = freezeFirstVersion(live);
    assertEquals(List.of(1, 2), versions(live).stream().map(EntityVersion::getVersion).toList());
    assertFalse(
        entityService().read(v1Copy).getValues().has("provisioningStatus"),
        "a copy starts with no run results of its own");

    // Legacy status-only snapshots recorded by an earlier release still share one copy when frozen,
    // and deleting the first sharer renumbers the shared copy to the remaining one.
    var versionRepo =
        getApplicationContext()
            .getBean(it.davidgreco.metacatalog.repository.EntityVersionRepository.class);
    var v2 = versions(live).getLast();
    var legacyTree = (com.fasterxml.jackson.databind.node.ObjectNode) v2.getAggregate().deepCopy();
    ((com.fasterxml.jackson.databind.node.ObjectNode) legacyTree.get("values"))
        .put("provisioningStatus", "PROVISIONED");
    var legacy = new EntityVersion();
    legacy.setEntity(entityService().read(rootId(live)));
    legacy.setVersion(3);
    legacy.setValues(legacyTree.get("values").deepCopy());
    legacy.setEntityTypeVersion(v2.getEntityTypeVersion());
    legacy.setPreviousVersionId(v2.getId());
    legacy.setCreatedAt(java.time.Instant.now());
    legacy.setAggregate(legacyTree);
    versionRepo.save(legacy);

    // A no-op write on a part against a legacy latest snapshot holding run fields records nothing;
    // a real rename records v4 and freezes v2 and v3 onto a single shared copy.
    entityService().update(mappedPartId(live), "{\"name\":\"m2\"}");
    assertEquals(List.of(1, 2, 3), versions(live).stream().map(EntityVersion::getVersion).toList());
    entityService().update(mappedPartId(live), "{\"name\":\"m3\"}");
    var afterLegacyFreeze = versions(live);
    assertEquals(
        List.of(1, 2, 3, 4), afterLegacyFreeze.stream().map(EntityVersion::getVersion).toList());
    var v2Copy = afterLegacyFreeze.get(1).getFrozenRootId();
    assertNotNull(v2Copy);
    assertEquals(v2Copy, afterLegacyFreeze.get(2).getFrozenRootId());
    entityService().deleteVersion(rootId(live), 2);
    assertEquals(3, entityService().read(v2Copy).getFrozenVersion());
  }

  @Test
  void copiesAreHiddenFromListsButReadableById() {
    var live = aggregate("hidden");
    var copyRootId = freezeFirstVersion(live);

    assertTrue(
        entityService().list("FvRoot", "").stream().noneMatch(e -> e.getId().equals(copyRootId)));
    assertTrue(entityService().listAll().stream().noneMatch(e -> e.getFrozenVersionOf() != null));
    assertTrue(
        entityService().listAllRelationships().stream()
            .noneMatch(
                r ->
                    r.getSource().getFrozenVersionOf() != null
                        || r.getTarget().getFrozenVersionOf() != null));
    assertTrue(
        mappingService().listAllEntityRelationships().stream()
            .noneMatch(r -> r.getSource().getFrozenVersionOf() != null));
    assertEquals(copyRootId, entityService().read(copyRootId).getId());
  }

  @Test
  void aCopyAcceptsRunResultsAndNothingElse() {
    var live = aggregate("locked");
    var copyRootId = freezeFirstVersion(live);
    var copyPart = copyMember(copyRootId, named("m")).getId();
    var otherCopyPart = copyMember(copyRootId, named("p")).getId();
    var liveVersions = versions(live).size();

    for (var refused :
        List.<org.junit.jupiter.api.function.Executable>of(
            () -> entityService().update(copyRootId, "{\"name\":\"changed\"}"),
            () -> entityService().updateValues(copyRootId, "{\"name\":\"changed\"}"),
            () -> entityService().updateValues(copyRootId, "{\"name\":\"locked\",\"version\":2}"),
            () -> entityService().link(copyPart, DEPENDS_ON, otherCopyPart),
            () -> entityService().unlink(otherCopyPart, DEPENDS_ON, copyPart),
            () -> entityService().delete(copyPart),
            () -> aggregateService().delete(copyRootId))) {
      var error = assertThrows(ServiceError.class, refused);
      assertTrue(error.getMessage().contains("version 1 of"), error.getMessage());
    }

    entityService()
        .updateValues(
            copyRootId,
            "{\"name\":\"locked\",\"provisioningStatus\":\"PROVISIONED\",\"provisioningResult\":\"ok\"}");
    assertEquals(
        "PROVISIONED",
        entityService().read(copyRootId).getValues().get("provisioningStatus").asText());
    assertEquals(liveVersions, versions(live).size(), "a run on a copy records no version");
    assertTrue(entityService().listVersions(copyRootId).isEmpty(), "nor a version of the copy");
  }

  @Test
  void theMappingUpdaterLeavesCopiesAlone() {
    var live = aggregate("updater");
    var copyRootId = freezeFirstVersion(live);
    awaitResource("updater/m2");

    entityService().update(rootId(live), "{\"name\":\"updater-renamed\"}");
    awaitResource("updater-renamed/m2");

    assertEquals(
        "updater/m",
        copyMember(copyRootId, ofType("FvResource")).getValues().get("label").asText());
  }

  @Test
  void deletingTheAggregateDeletesItsCopiesUnlessOneIsStillApplied() {
    var live = aggregate("teardown");
    var copyRootId = freezeFirstVersion(live);
    var copyResource = copyMember(copyRootId, ofType("FvResource")).getId();

    // A failed run can leave a resource provisioned under a root that is not: the resource alone
    // is enough to refuse.
    entityService()
        .updateValues(
            copyResource,
            "{\"label\":\"teardown/m\",\"provisioningStatus\":\"PROVISIONED\",\"provisioningResult\":\"ok\"}");
    var refused = assertThrows(ServiceError.class, () -> aggregateService().delete(rootId(live)));
    assertTrue(refused.getMessage().contains("version 1"), refused.getMessage());

    entityService()
        .updateValues(
            copyResource,
            "{\"label\":\"teardown/m\",\"provisioningStatus\":\"UNPROVISIONED\",\"provisioningResult\":\"ok\"}");
    aggregateService().delete(rootId(live));

    var entities = getApplicationContext().getBean(EntityRepository.class);
    assertFalse(entities.existsById(copyRootId));
    assertFalse(entities.existsById(copyResource));
  }

  @Test
  void aVersionCanBeDeletedAndItsCopyGoesWithIt() {
    var live = aggregate("prune");
    var v1Copy = freezeFirstVersion(live);
    entityService().update(mappedPartId(live), "{\"name\":\"m3\"}");
    var v2Copy = versions(live).get(1).getFrozenRootId();

    entityService().deleteVersion(rootId(live), 2);

    var versions = versions(live);
    assertEquals(List.of(1, 3), versions.stream().map(EntityVersion::getVersion).toList());
    assertEquals(versions.get(0).getId(), versions.get(1).getPreviousVersionId(), "relinked");
    var entities = getApplicationContext().getBean(EntityRepository.class);
    assertFalse(entities.existsById(v2Copy));
    assertTrue(entities.existsById(v1Copy));

    var current =
        assertThrows(ServiceError.class, () -> entityService().deleteVersion(rootId(live), 3));
    assertTrue(current.getMessage().contains("current"), current.getMessage());
    assertThrows(NotFoundException.class, () -> entityService().deleteVersion(rootId(live), 2));
  }

  @Test
  void allVersionsCanBeDeletedAtOnceKeepingTheCurrentOne() {
    var live = aggregate("wipe");
    var v1Copy = freezeFirstVersion(live);
    entityService().update(mappedPartId(live), "{\"name\":\"m3\"}");

    entityService().deleteAllVersions(rootId(live));

    var versions = versions(live);
    assertEquals(List.of(3), versions.stream().map(EntityVersion::getVersion).toList());
    assertNull(versions.getFirst().getPreviousVersionId());
    assertFalse(getApplicationContext().getBean(EntityRepository.class).existsById(v1Copy));
  }

  @Test
  void aVersionWhoseCopyIsStillAppliedCannotBeDeleted() {
    var live = aggregate("applied");
    var v1Copy = freezeFirstVersion(live);
    entityService()
        .updateValues(
            v1Copy,
            "{\"name\":\"applied\",\"provisioningStatus\":\"PROVISIONED\",\"provisioningResult\":\"ok\"}");

    var refused =
        assertThrows(ServiceError.class, () -> entityService().deleteVersion(rootId(live), 1));
    assertTrue(refused.getMessage().contains("PROVISIONED"), refused.getMessage());
    assertThrows(ServiceError.class, () -> entityService().deleteAllVersions(rootId(live)));
    assertEquals(2, versions(live).size());
  }

  @Test
  void aMappingRuleACopyUsesCannotBeDeleted() {
    var live = aggregate("rule");
    freezeFirstVersion(live);
    var rule =
        mappingService().list().stream()
            .filter(m -> m.getSource().getName().equals("FvMapped"))
            .findFirst()
            .orElseThrow();

    var refused = assertThrows(ServiceError.class, () -> mappingService().delete(rule.getId()));
    assertTrue(refused.getMessage().contains(" of aggregate "), refused.getMessage());
  }

  @Test
  void aTypeVersionACopyPinsCannotBeDeletedAndTheRefusalSaysSo() {
    var live = aggregate("pinned");
    freezeFirstVersion(live);
    int pinned = entityTypeService().read("FvPlain").getVersion();
    entityTypeService()
        .createVersion("FvPlain", List.of("FvPartTrait"), Optional.empty(), NAME_SCHEMA);

    var refused =
        assertThrows(
            ServiceError.class, () -> entityTypeService().deleteVersion("FvPlain", pinned));
    assertTrue(refused.getMessage().contains("frozen copies"), refused.getMessage());
  }

  @Test
  void anEntityOutsideAnAggregateIsNeverFrozen() {
    entityTypeService()
        .create("FvOutside", List.of(BuiltInTraits.VERSIONABLE), Optional.empty(), NAME_SCHEMA);
    var plain = entityService().create("FvOutside", "{\"name\":\"a\"}");
    entityService().update(plain.getId(), "{\"name\":\"b\"}");

    assertNull(entityService().listVersions(plain.getId()).getFirst().getFrozenRootId());
  }
}
