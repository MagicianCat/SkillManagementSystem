package com.company.skillplatform.agent.application;

import com.company.skillplatform.agent.domain.AgentRun;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class AgentResourceDeliveryTest {
    private final JdbcTemplate db=mock(JdbcTemplate.class);
    private final AgentResourceDelivery service=new AgentResourceDelivery(db,new ObjectMapper(),null,null,null,null,null,null);
    private final AgentRun run=new AgentRun("fixture-run",7L,"skill-advisor",null,null,Instant.MAX,"ACTIVE");

    @Test
    void resourcesDeclarationRequiresSelections() {
        assertThrows(IllegalArgumentException.class,()->service.submit(run,"RESOURCES",List.of(),List.of(),List.of(),List.of()));
        verifyNoInteractions(db);
    }

    @Test
    void answerOnlyCannotCarryAResourceSelection() {
        var choice=new AgentResourceDelivery.Selection("other-run-candidate","RESOURCE");
        assertThrows(IllegalArgumentException.class,()->service.submit(run,"ANSWER_ONLY",List.of(choice),
                List.of(),List.of(),List.of()));
        verifyNoInteractions(db);
    }
}
