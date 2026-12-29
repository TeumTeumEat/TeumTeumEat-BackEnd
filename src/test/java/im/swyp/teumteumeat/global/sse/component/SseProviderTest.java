package im.swyp.teumteumeat.global.sse.component;

import im.swyp.teumteumeat.domains.category.application.dto.response.DocumentStatusResponse;
import im.swyp.teumteumeat.domains.category.domain.constant.DocumentErrorType;
import im.swyp.teumteumeat.domains.document.domain.constant.FileStatus;
import im.swyp.teumteumeat.global.sse.dto.EmitterDto;
import im.swyp.teumteumeat.global.sse.repository.InMemoryEmitterRepository;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

// 문서 처리가 끝나거나 제한 시간이 지났을 때 SSE 연결이 정상 종료되는지 확인
class SseProviderTest {

    private static final String KEY = "1:2";
    private static final String EMITTER_ID = KEY + ":100";
    private static final String EVENT_NAME = "document_processing_status";

    private final InMemoryEmitterRepository emitterRepository = new InMemoryEmitterRepository();
    private final SseProvider sseProvider = new SseProvider(emitterRepository);

    @ParameterizedTest
    @EnumSource(value = FileStatus.class, names = {"COMPLETED", "FAILED"})
    void 종료_상태를_전송하면_연결을_종료한다(FileStatus status) throws IOException {
        SseEmitter emitter = mock(SseEmitter.class);
        emitterRepository.save(EMITTER_ID, emitter);

        sseProvider.sendEvent(KEY, EVENT_NAME, response(status));

        verify(emitter).send(any(SseEmitter.SseEventBuilder.class));
        verify(emitter).complete();
        assertThat(emitterRepository.findAllEmitterStartWithById(KEY)).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = FileStatus.class, names = {"PENDING", "PROCESSING"})
    void 처리_중인_상태를_전송하면_연결을_유지한다(FileStatus status) {
        SseEmitter emitter = mock(SseEmitter.class);
        emitterRepository.save(EMITTER_ID, emitter);

        sseProvider.sendEvent(KEY, EVENT_NAME, response(status));

        verify(emitter, never()).complete();
        assertThat(emitterRepository.findAllEmitterStartWithById(KEY)).containsKey(EMITTER_ID);
    }

    @Test
    void 이미_종료된_연결에_전송해도_예외를_전파하지_않는다() throws IOException {
        SseEmitter emitter = mock(SseEmitter.class);
        doThrow(new IllegalStateException("ResponseBodyEmitter has already completed"))
                .when(emitter).send(any(SseEmitter.SseEventBuilder.class));
        emitterRepository.save(EMITTER_ID, emitter);

        assertThatCode(() -> sseProvider.sendEvent(KEY, EVENT_NAME, response(FileStatus.COMPLETED)))
                .doesNotThrowAnyException();

        assertThat(emitterRepository.findAllEmitterStartWithById(KEY)).isEmpty();
    }

    @Test
    void 종료_상태를_전송하면_해당_문서의_이벤트_캐시만_삭제한다() {
        String otherKey = "1:20";
        sseProvider.sendEvent(KEY, EVENT_NAME, response(FileStatus.PROCESSING));
        sseProvider.sendEvent(otherKey, EVENT_NAME, response(FileStatus.PROCESSING));

        sseProvider.sendEvent(KEY, EVENT_NAME, response(FileStatus.COMPLETED));

        assertThat(emitterRepository.findAllEventCacheStartWithById(KEY + ":")).isEmpty();
        assertThat(emitterRepository.findAllEventCacheStartWithById(otherKey + ":")).hasSize(1);
    }

    @Test
    void 처리_중에_재연결하면_놓친_이벤트를_복구하고_연결을_유지한다() throws IOException {
        SseEmitter emitter = mock(SseEmitter.class);
        sseProvider.sendEvent(KEY, EVENT_NAME, response(FileStatus.PROCESSING));

        boolean recovered = sseProvider.recoverEvents(emitter, EMITTER_ID, KEY, KEY + ":0");

        assertThat(recovered).isTrue();
        verify(emitter).send(any(SseEmitter.SseEventBuilder.class));
        verify(emitter, never()).complete();
    }

    @Test
    void 제한_시간이_지나면_예외_없이_연결을_종료한다() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new SseTestController(sseProvider)).build();
        MvcResult result = mockMvc.perform(get("/sse"))
                .andExpect(request().asyncStarted())
                .andReturn();

        MockAsyncContext asyncContext = (MockAsyncContext) result.getRequest().getAsyncContext();
        for (AsyncListener listener : asyncContext.getListeners()) {
            listener.onTimeout(new AsyncEvent(asyncContext));
        }

        // 만료 콜백에서 종료하지 않으면 결과가 AsyncRequestTimeoutException으로 설정됨
        assertThat(result.getAsyncResult(1000)).isNull();
        assertThat(emitterRepository.findAllEmitterStartWithById(KEY)).isEmpty();
    }

    private static DocumentStatusResponse response(FileStatus status) {
        DocumentErrorType reason = status == FileStatus.FAILED ? DocumentErrorType.values()[0] : null;
        return new DocumentStatusResponse(status, null, reason);
    }

    @RestController
    private record SseTestController(SseProvider sseProvider) {

        @GetMapping("/sse")
        SseEmitter subscribe() {
            EmitterDto dto = sseProvider.createEmitter(KEY);
            return dto.emitter();
        }
    }
}
