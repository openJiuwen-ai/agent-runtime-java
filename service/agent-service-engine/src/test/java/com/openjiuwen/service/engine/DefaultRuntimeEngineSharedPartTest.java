/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.goal.InMemoryGoalService;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.engine.GoalAgentRegistration;
import com.openjiuwen.service.spec.engine.InputDecision;
import com.openjiuwen.service.spec.goal.CreateGoal;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for the shared part of a session a goal refers to.
 *
 * @since 0.1.6
 */
class DefaultRuntimeEngineSharedPartTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    /** What the handler asks the user; outside ASCII, so that the file stays readable in any encoding. */
    private static final String QUESTION = "\u8bf7\u786e\u8ba4";

    private final GoalService goals = new InMemoryGoalService();

    private final Handler handler = new Handler();

    private DefaultRuntimeEngine engine;

    @AfterEach
    void tearDown() {
        engine.close();
    }

    private void start() {
        // "确认" goes on with the goal that is open; anything else starts a goal.
        engine = new DefaultRuntimeEngine(agentId -> new GoalAgentRegistration(context -> {
            String text = String.valueOf(context.input().getMessages().get(0).get("content"));
            return text.startsWith("确认") && !context.openGoals().isEmpty()
                    ? InputDecision.continueGoal(context.openGoals().get(0).goal().goalId())
                    : InputDecision.newGoal();
        }, () -> handler), null, goals, 64, java.time.Clock.systemUTC(), 2);
    }

    private String turn(String text) {
        List<com.openjiuwen.service.spec.engine.OutputEvent> events = engine.stream(input(text)).collectList()
                .block(TIMEOUT);
        assertThat(events).isNotNull();
        return events.get(0).goalId();
    }

    private static com.openjiuwen.service.spec.engine.InboundMessage input(String text) {
        return com.openjiuwen.service.spec.engine.InboundMessage.userInput("agent-1", "session-1", "m-" + text,
                new com.openjiuwen.service.spec.engine.TrustedSubject("tenant-1", "user-1", "default", null),
                List.of(com.openjiuwen.service.spec.engine.ContentPart.text(text)));
    }

    private ServeRequest requestFor(String text) {
        return handler.requests.stream().filter(request -> text.equals(content(request))).findFirst().orElseThrow();
    }

    private static String content(ServeRequest request) {
        return String.valueOf(request.getMessages().get(0).get("content"));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> conversationOf(ServeRequest request) {
        Object shared = request.getMetadata().get(Requests.KEY_SHARED_PART);
        assertThat(shared).as("shared part of the request").isNotNull();
        return (List<Map<String, Object>>) ((Map<String, Object>) shared).get("conversation");
    }

    @Test
    void firstRun_handedTheSharedPartAsItWasWhenTheGoalWasCreated() {
        // Given: a first goal in the session, which was answered.
        start();
        handler.answer = request -> "会场地址：示例路 1 号";
        String first = turn("查询会场地址");

        // When: a second goal starts after more was said in the session.
        turn("另外查一下航班");

        // Then: the first goal refers to nothing but itself; the second to what was said before it.
        assertThat(conversationOf(requestFor("查询会场地址"))).isEmpty();
        assertThat(conversationOf(requestFor("另外查一下航班"))).extracting(entry -> entry.get("text"))
                .containsExactly("查询会场地址", "会场地址：示例路 1 号");
        assertThat(goals.read(first).getSharedBaseline()).isNotNull();
    }

    @Test
    void laterRuns_handNothing_andLaterInputsStayOutsideTheBaseline() {
        // Given: a goal that waits for the user.
        start();
        handler.answer = request -> QUESTION;
        handler.asks = true;
        String goal = turn("订酒店");
        handler.asks = false;
        // The user says something else in the session meanwhile: it starts another goal.
        handler.answer = request -> "航班信息";
        turn("另外查一下航班");

        // When: the first goal is answered.
        handler.answer = request -> "已预订";
        turn("确认");

        // Then: only the first run of a goal carried the shared part, and nothing said after its
        // creation is part of it.
        assertThat(handler.requests).extracting(DefaultRuntimeEngineSharedPartTest::content)
                .containsExactly("订酒店", "另外查一下航班", "确认");
        assertThat(conversationOf(requestFor("订酒店"))).isEmpty();
        assertThat(conversationOf(requestFor("另外查一下航班")))
                .extracting(entry -> entry.get("text")).containsExactly("订酒店", QUESTION);
        assertThat(requestFor("确认").getMetadata()).doesNotContainKey(Requests.KEY_SHARED_PART);
    }

    @Test
    void sharedPart_holdsWhatAGoalSaidBesidesItsAnswer() {
        // Given: a goal whose answer is followed by a suggestion of another service.
        start();
        handler.answer = request -> "机票已订";
        handler.message = "需要预订酒店吗？";
        turn("订机票");

        // When: another goal starts in the session.
        turn("查会场地址");

        // Then: the suggestion the agent made is part of the conversation the later goal refers
        // to. The answer is noted when the run ends, so it comes after what was said during it.
        assertThat(conversationOf(requestFor("查会场地址"))).extracting(entry -> entry.get("text"))
                .containsExactly("订机票", "需要预订酒店吗？", "机票已订");
        assertThat(String.valueOf(requestFor("查会场地址").getMetadata().get(Requests.KEY_SHARED_PART)))
                .contains("订机票").contains("查会场地址");
    }

    @Test
    void sharedPart_ofAGoalCreatedFirstInItsSession_holdsTheGoalsOfTheSessionOnly() {
        start();
        String goal = turn("订机票");
        assertThat(conversationOf(requestFor("订机票"))).isEmpty();
        assertThat(goals.readSharedContext(goal).goals()).extracting(sessionGoal -> sessionGoal.goalId())
                .containsExactly(goal);
    }

    /** A handler whose answers the tests set, which keeps what it was asked. */
    private static final class Handler implements AgentHandler {
        private final List<ServeRequest> requests = new CopyOnWriteArrayList<>();

        private static volatile java.util.function.Function<ServeRequest, String> answer = request -> "done";

        private static volatile boolean asks;

        private static volatile String message;

        @Override
        public QueryResponse query(ServeRequest request) {
            throw new UnsupportedOperationException("the engine streams");
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            requests.add(request);
            String reply = answer.apply(request);
            if (message != null) {
                // What the agent tells the user besides its answer, such as a service it suggests.
                observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("event", "message", "content", message)));
                message = null;
            }
            if (asks) {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of("type", "__interaction__",
                        "message", reply, "toolCallId", "call-1", "toolName", "ask")));
                return;
            }
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, reply));
            observer.onComplete(new QueryResponse(reply, request.getConversationId()));
        }
    }
}
