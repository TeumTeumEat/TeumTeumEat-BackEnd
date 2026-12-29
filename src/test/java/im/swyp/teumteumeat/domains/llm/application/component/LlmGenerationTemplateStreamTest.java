package im.swyp.teumteumeat.domains.llm.application.component;

import im.swyp.teumteumeat.domains.llm.domain.service.LLMService;
import im.swyp.teumteumeat.global.component.DistributedLockFacade;
import im.swyp.teumteumeat.global.sse.component.LlmStreamProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter.SseEventBuilder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LlmGenerationTemplateStreamTest {

    private static final String COOLDOWN_KEY = "cooldown:test";
    private static final String PROMPT = "prompt";

    private final LLMService llmService = mock(LLMService.class);
    private final LlmStreamProvider llmStreamProvider = mock(LlmStreamProvider.class);
    private final DistributedLockFacade distributedLockFacade = mock(DistributedLockFacade.class);
    private final SseEmitter emitter = mock(SseEmitter.class);
    private final LlmGenerationTemplate template =
            new LlmGenerationTemplate(llmService, llmStreamProvider, distributedLockFacade);

    @BeforeEach
    void setUp() {
        when(llmStreamProvider.createStreamEmitter(anyLong())).thenReturn(emitter);
    }

    @Test
    @DisplayName("본문 전송 중 연결이 끊기면 LLM 구독을 해제하고 저장하지 않는다")
    void executeStreamSummary_whenDisconnectedDuringBody_thenCancelSubscription() throws Exception {
        // given
        Sinks.Many<String> llmStream = Sinks.many().multicast().directBestEffort();
        when(llmService.generateContentStream(PROMPT)).thenReturn(llmStream.asFlux());
        doThrow(new AsyncRequestNotUsableException("Broken pipe")).when(emitter).send(any(SseEventBuilder.class));
        AtomicBoolean saved = new AtomicBoolean();
        template.executeStreamSummary(COOLDOWN_KEY, PROMPT, content -> {
            saved.set(true);
            return content;
        }, title -> title, null);

        // when
        llmStream.tryEmitNext("첫 번째");
        int subscriberCount = llmStream.currentSubscriberCount();
        llmStream.tryEmitNext("두 번째");
        llmStream.tryEmitComplete();

        // then
        assertThat(subscriberCount).isZero();
        assertThat(saved).isFalse();
        verify(emitter, times(1)).send(any(SseEventBuilder.class));
        verify(emitter, never()).completeWithError(any());
        verify(distributedLockFacade).deleteCooldownKey(COOLDOWN_KEY);
    }

    static Stream<Exception> titleSendFailures() {
        return Stream.of(
                new AsyncRequestNotUsableException("Broken pipe"),
                new IllegalStateException("ResponseBodyEmitter has already completed")
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("titleSendFailures")
    @DisplayName("제목 전송에 실패해도 저장된 요약글의 후처리를 실행한다")
    void executeStreamSummary_whenTitleSendFails_thenRunPostAction(Exception sendFailure) throws Exception {
        // given
        when(llmService.generateContentStream(PROMPT)).thenReturn(Flux.just("본문"));
        doNothing().doThrow(sendFailure).when(emitter).send(any(SseEventBuilder.class));
        CompletableFuture<String> postProcessed = new CompletableFuture<>();

        // when
        template.executeStreamSummary(COOLDOWN_KEY, PROMPT, content -> content, title -> title, postProcessed::complete);

        // then
        assertThat(postProcessed.get(3, SECONDS)).isEqualTo("본문");
        verify(distributedLockFacade, timeout(3000)).deleteCooldownKey(COOLDOWN_KEY);
        verify(emitter, never()).completeWithError(any());
    }

    @Test
    @DisplayName("정상 완료되면 본문과 제목을 전송한 뒤 연결을 종료하고 후처리를 실행한다")
    void executeStreamSummary_whenCompleted_thenCompleteEmitterAndRunPostAction() throws Exception {
        // given
        when(llmService.generateContentStream(PROMPT)).thenReturn(Flux.just("본", "문"));
        CompletableFuture<String> postProcessed = new CompletableFuture<>();

        // when
        template.executeStreamSummary(COOLDOWN_KEY, PROMPT, content -> content, title -> title, postProcessed::complete);

        // then
        assertThat(postProcessed.get(3, SECONDS)).isEqualTo("본문");
        verify(emitter, times(3)).send(any(SseEventBuilder.class));
        verify(emitter).complete();
        verify(distributedLockFacade, timeout(3000)).deleteCooldownKey(COOLDOWN_KEY);
    }

    @Test
    @DisplayName("LLM 오류가 발생하면 연결을 오류로 종료한다")
    void executeStreamSummary_whenLlmFails_thenCompleteWithError() {
        // given
        IOException llmError = new IOException("LLM 연결 실패");
        when(llmService.generateContentStream(PROMPT)).thenReturn(Flux.error(llmError));

        // when
        template.executeStreamSummary(COOLDOWN_KEY, PROMPT, content -> content, title -> title, null);

        // then
        verify(emitter).completeWithError(llmError);
        verify(distributedLockFacade).deleteCooldownKey(COOLDOWN_KEY);
    }
}
