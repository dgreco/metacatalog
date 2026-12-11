package it.davidgreco.metacatalog.repository;

import it.davidgreco.metacatalog.entity.EntityLifeCycleEvent;
import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Repository interface for {@link EntityLifeCycleEvent} persistence operations.
 *
 * <p>Provides methods for querying entity lifecycle events, which are used to track entity changes
 * and trigger automatic mapping operations.
 */
public interface EntityLifeCycleEventRepository extends JpaRepository<EntityLifeCycleEvent, Long> {

  /**
   * Finds all lifecycle events with the specified event type and status.
   *
   * @param eventType the type of event (e.g., "SOURCE_CREATED", "SOURCE_UPDATED")
   * @param eventStatus the status of the event (e.g., "PENDING", "PROCESSED")
   * @return list of matching lifecycle events
   */
  List<EntityLifeCycleEvent> findByEventTypeAndEventStatus(String eventType, String eventStatus);

  /**
   * Finds all lifecycle events with the specified event type and status in the order they were
   * recorded, so dependent mapping sources queued together are derived after the sources they read
   * through.
   *
   * @param eventType the type of event (e.g., "SOURCE_CREATED", "SOURCE_UPDATED")
   * @param eventStatus the status of the event (e.g., "PENDING", "PROCESSED")
   * @return matching lifecycle events ordered by ascending id
   */
  List<EntityLifeCycleEvent> findByEventTypeAndEventStatusOrderByIdAsc(
      String eventType, String eventStatus);

  /**
   * Finds lifecycle events of the given type and status recorded for any of the given entities.
   *
   * @param entityIds the ids of the entities
   * @param eventType the type of event
   * @param eventStatus the status of the event
   * @return matching lifecycle events
   */
  List<EntityLifeCycleEvent> findByEntityIdInAndEventTypeAndEventStatus(
      Collection<String> entityIds, String eventType, String eventStatus);

  /**
   * Whether an event of the given type and status is recorded for an entity.
   *
   * @param entityId the id of the entity the event is about
   * @param eventType the type of event
   * @param eventStatus the status of the event
   * @return true if at least one such event exists
   */
  boolean existsByEntityIdAndEventTypeAndEventStatus(
      String entityId, String eventType, String eventStatus);
}
