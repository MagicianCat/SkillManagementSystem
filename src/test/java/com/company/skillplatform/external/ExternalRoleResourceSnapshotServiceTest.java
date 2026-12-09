package com.company.skillplatform.external;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ExternalRoleResourceSnapshotServiceTest {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final ExternalResourceAvailabilityService availability = mock(ExternalResourceAvailabilityService.class);
    private final ExternalRoleResourceSnapshotService service = new ExternalRoleResourceSnapshotService(
            db, availability, mock(PlatformTransactionManager.class),new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    private final ExternalRoleResourceSnapshotService.Snapshot snapshot =
            new ExternalRoleResourceSnapshotService.Snapshot(4L, 8L, 12L);

    @Test
    void olderSnapshotCannotApplyEvenIfItReceivedEveryResource() {
        when(db.queryForObject(eq("SELECT resource_snapshot_generation FROM external_role WHERE id=?"),
                eq(Long.class), eq(8L))).thenReturn(13L);
        receivingSnapshot();
        when(db.queryForList(contains("external_role_resource_snapshot_item WHERE snapshot_id="),eq(4L)))
                .thenReturn(List.of(Map.of("resource_id",11L,"receive_status","SUCCEEDED")));

        assertThat(service.complete(snapshot)).isFalse();

        verify(db).update(contains("SET status=? WHERE id=?"),eq("SUPERSEDED"),eq(4L));
        verify(db,never()).update(contains("INSERT INTO external_role_resource(role_id"),any(),any(),any());
        verify(availability).recalculate(11L);
    }

    @Test
    void partialSnapshotDoesNotModifyRoleMembership() {
        when(db.queryForObject(eq("SELECT resource_snapshot_generation FROM external_role WHERE id=?"),
                eq(Long.class),eq(8L))).thenReturn(12L);
        when(db.queryForObject(eq("SELECT status FROM external_role_resource_snapshot WHERE id=?"),
                eq(String.class),eq(4L))).thenReturn("RECEIVING");
        receivingSnapshot();
        when(db.queryForList(contains("external_role_resource_snapshot_item WHERE snapshot_id="),eq(4L)))
                .thenReturn(List.of(Map.of("receive_status","FAILED")));

        assertThat(service.complete(snapshot)).isFalse();

        verify(db).update(contains("SET status=? WHERE id=?"),eq("PARTIAL_FAILED"),eq(4L));
        verify(db,never()).update(contains("SET status='INACTIVE',inactive_at"),any(),any());
        verifyNoInteractions(availability);
    }

    private void receivingSnapshot() {
        when(db.queryForMap(eq("SELECT * FROM external_role_resource_snapshot WHERE id=? FOR UPDATE"),eq(4L)))
                .thenReturn(Map.of("status","RECEIVING","expected_count",1L));
    }
}
