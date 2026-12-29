package im.swyp.teumteumeat.domains.llm.application.component;

import im.swyp.teumteumeat.domains.llm.domain.service.LLMService;
import im.swyp.teumteumeat.global.common.CommonResponseCode;
import im.swyp.teumteumeat.global.component.DistributedLockFacade;
import im.swyp.teumteumeat.global.exception.BaseException;
import im.swyp.teumteumeat.global.sse.component.LlmStreamProvider;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class LlmGenerationTemplateTest {

    private final LLMService llmService = mock(LLMService.class);
    private final DistributedLockFacade distributedLockFacade = mock(DistributedLockFacade.class);
    private final LlmGenerationTemplate template =
            new LlmGenerationTemplate(llmService, mock(LlmStreamProvider.class), distributedLockFacade);

    @Test
    void 동기_생성에서_락을_획득하지_못하면_생성하지_않고_TOO_MANY_REQUESTS를_던진다() {
        when(distributedLockFacade.tryExecuteWithLock(eq("lock:test"), anyLong(), anyLong(), any(), any()))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> template.executeSyncSummary("lock:test", "prompt", content -> content, null))
                .isInstanceOfSatisfying(BaseException.class, e ->
                        assertThat(e.getResponseCode())
                                .isEqualTo(CommonResponseCode.TOO_MANY_REQUESTS));
        verifyNoInteractions(llmService);
    }
}
