package com.company.skillplatform.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.*;

/** Runs against a separately started local Java/DSH fixture with an authenticated fixture user. */
@EnabledIfEnvironmentVariable(named="ROLE_RESOURCE_E2E_TOKEN",matches=".+")
class RoleResourceDeliveryLiveE2ETest {
    private final ObjectMapper json=new ObjectMapper();
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String token=env("ROLE_RESOURCE_E2E_TOKEN");
    private final URI base=URI.create(env("ROLE_RESOURCE_E2E_URL"));

    @Test
    void retrievesAndDownloadsBothArchiveKindsAcrossTurns() throws Exception {
        assertEquals("127.0.0.1",base.getHost(),"Use a dedicated loopback fixture");
        String role=env("ROLE_RESOURCE_E2E_ROLE");
        String source=env("ROLE_RESOURCE_E2E_SOURCE");
        var session=post("/api/v1/agent/sessions",Map.of("profileKey","skill-advisor"),200)
                .path("session").path("sessionKey").asText();
        assertFalse(session.isEmpty());
        verify(session,"请查询来源 "+source+" 的外部角色 "+role+"，只给我该角色的原始规约 ZIP。","RULES","ROLE_RESOURCE_E2E_RULES_SHA256");
        verify(session,"同一角色的项目上下文原始 ZIP 也发给我。","CONTEXT","ROLE_RESOURCE_E2E_CONTEXT_SHA256");
    }

    private void verify(String session,String question,String kind,String hashEnv) throws Exception {
        String path="/api/v1/agent/sessions/"+session;
        String run=post(path+"/messages",Map.of("content",question),202).path("runKey").asText();
        Instant deadline=Instant.now().plusSeconds(150);
        while(true) {
            var current=json.readTree(request("/api/v1/agent/runs/"+run,null,200));
            String status=current.path("status").asText();
            if("SUCCEEDED".equals(status)) break;
            assertTrue(Instant.now().isBefore(deadline) && ("PENDING".equals(status)||"RUNNING".equals(status)),current::toString);
            Thread.sleep(1000);
        }
        var history=json.readTree(request(path,null,200));
        for(JsonNode message:history.path("messages")) {
            if(!run.equals(message.path("runKey").asText()) || !"ASSISTANT".equals(message.path("role").asText())) continue;
            for(JsonNode item:message.path("resourceDelivery").path("items")) {
                if(!kind.equals(item.path("type").asText())) continue;
                String url=item.path("downloadUrl").asText();
                assertTrue(url.startsWith("/api/v1/agent/runs/"+run+"/resource-downloads/"));
                byte[] bytes=request(url,null,200);
                assertEquals(env(hashEnv),HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
                return;
            }
        }
        fail("Missing structured "+kind+" delivery for "+run);
    }

    private JsonNode post(String path,Object body,int expected) throws Exception {
        return json.readTree(request(path,json.writeValueAsString(body),expected));
    }

    private byte[] request(String path,String body,int expected) throws Exception {
        var builder=HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(20))
                .header("Authorization","Bearer "+token);
        if(body!=null) builder.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        var response=http.send(builder.build(),HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(expected,response.statusCode(),path);
        return response.body();
    }

    private static String env(String name) {
        String value=System.getenv(name);
        if(value==null || value.isBlank()) throw new IllegalArgumentException(name+" is required for the live fixture");
        return value;
    }
}
