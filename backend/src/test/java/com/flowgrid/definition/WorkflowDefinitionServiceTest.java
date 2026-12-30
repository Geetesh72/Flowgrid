package com.flowgrid.definition;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

class WorkflowDefinitionServiceTest {
    private final WorkflowDefinitionService service = new WorkflowDefinitionService(new InMemoryWorkflowRepository());

    @Test
    void registrationSnapshotsEveryCollection() {
        var dependencies = new ArrayList<>(List.of("validate"));
        var tasks = new ArrayList<>(List.of(new WorkflowTask("validate", List.of()),
                new WorkflowTask("payment", dependencies)));
        var saved = service.register("order", "Order", tasks);
        tasks.clear();
        dependencies.clear();

        assertThat(saved.version()).isOne();
        assertThat(saved.createdAt()).isNotNull();
        assertThat(service.get("order", 1)).isEqualTo(saved);
        assertThat(saved.tasks().getLast().dependsOn()).containsExactly("validate");
        assertThatThrownBy(() -> saved.tasks().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> saved.tasks().getLast().dependsOn().clear())
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> service.list().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void failedRegistrationsLeaveRepositoryUnchanged() {
        var tasks = List.of(new WorkflowTask("a", List.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> service.register("order", "Order", List.of()));
        assertThat(service.list()).isEmpty();
        var first = service.register("order", "First", tasks);
        assertThatThrownBy(() -> service.register("order", "Second", tasks))
                .isInstanceOf(WorkflowDefinitionService.DuplicateWorkflowException.class);
        assertThat(service.list()).containsExactly(first);
        assertThatThrownBy(() -> service.get("order", 2))
                .isInstanceOf(WorkflowDefinitionService.WorkflowNotFoundException.class);
    }
}
