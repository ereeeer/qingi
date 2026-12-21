package com.qingyi.translator.translation;

import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class TranslationCoordinatorTest {
    private static final List<String> KEYS = List.of("Post", "Follow", "Back");

    private String response(String content) {
        JSONObject message = new JSONObject().put("content", content);
        JSONObject choice = new JSONObject().put("message", message);
        return new JSONObject().put("choices", new JSONArray().put(choice)).toString();
    }

    @Test public void preservesIdsAcrossFencedOutOfOrderPartialReply() {
        String raw = response("""
                ```json
                [{"id":"2","zh":"返回"},{"id":7,"zh":"越界"},{"id":0,"zh":" 发帖 "}]
                ```
                """);
        assertArrayEquals(new String[]{"发帖", null, "返回"}, AiBatch.decode(raw, KEYS));
    }

    @Test public void ambiguousIdDoesNotOverwriteAnotherResult() {
        String raw = response("""
                {"translations":[{"id":1,"zh":"关注"},{"id":0,"zh":"发帖"},
                {"id":1,"zh":"冲突"},{"id":2.5,"zh":"无效"}]}
                """);
        assertArrayEquals(new String[]{"发帖", null, null}, AiBatch.decode(raw, KEYS));
    }

    @Test public void rejectsEchoNullAndNonText() {
        String raw = response("""
                [{"id":0,"zh":"post"},{"id":1,"zh":null},{"id":2,"zh":42}]
                """);
        assertArrayEquals(new String[3], AiBatch.decode(raw, KEYS));
    }

    @Test public void malformedAndTruncatedResponsesStayUnresolved() {
        for (String raw : new String[]{null, "", "{}", "not JSON", response("[{"),
                response("[]"), response("```\n```")}) {
            assertArrayEquals(new String[3], AiBatch.decode(raw, KEYS));
        }
    }

    @Test public void boundsWorkByCountAndInputSize() {
        assertEquals(10, AiBatch.end(Collections.nCopies(23, "ok"), 0));
        assertEquals(23, AiBatch.end(Collections.nCopies(23, "ok"), 20));
        assertEquals(3, AiBatch.end(Collections.nCopies(8, "x".repeat(1800)), 0));
        assertEquals(1, AiBatch.end(List.of("x".repeat(6001)), 0));
    }

    @Test public void retryAfterUsesMonotonicDeadlineAndSingleRecoveryProbe() {
        EndpointGate gate = new EndpointGate();
        gate.finish(429, "12", 10, 0);
        assertFalse(gate.acquire(12009));
        assertTrue(gate.acquire(12010));
        assertFalse(gate.acquire(12011));
        gate.finish(200, null, 12012, 0);
        assertTrue(gate.acquire(12013));
        assertTrue(gate.acquire(12013));
    }

    @Test public void honorsHttpDateAndBacksOffOnTransportFailure() {
        EndpointGate gate = new EndpointGate();
        gate.finish(503, "Thu, 1 Jan 1970 00:00:10 GMT", 100, 2000);
        assertFalse(gate.acquire(8099));
        assertTrue(gate.acquire(8100));
        gate.finish(0, "bad", 8200, 0);
        assertFalse(gate.acquire(10199));
        assertTrue(gate.acquire(10200));
    }

    @Test public void providerFailuresAreIsolatedAndBackoffIsBounded() {
        EndpointGate gate = new EndpointGate();
        gate.finish(429, "9223372036854775807", 0, 0);
        assertFalse(gate.acquire(86399999));
        assertTrue(new EndpointGate().acquire(1));
        assertTrue(gate.acquire(86400000));
    }
}
