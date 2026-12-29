package im.swyp.teumteumeat.domains.llm.application.component;

import im.swyp.teumteumeat.domains.llm.domain.service.LLMService;
import im.swyp.teumteumeat.global.common.CommonResponseCode;
import im.swyp.teumteumeat.global.component.DistributedLockFacade;
import im.swyp.teumteumeat.global.exception.BaseException;
import im.swyp.teumteumeat.global.sse.component.LlmStreamProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;
import reactor.core.Disposables;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

@Component
@RequiredArgsConstructor
@Slf4j
public class LlmGenerationTemplate {
    private final LLMService llmService;
    private final LlmStreamProvider llmStreamProvider;
    private final DistributedLockFacade distributedLockFacade;

    public <T> T executeSyncSummary(String lockKey, String prompt,
                                    Function<String, T> saveAction,
                                    Consumer<T> postAction) {
        return distributedLockFacade.tryExecuteWithLock(lockKey, 1, 60, TimeUnit.SECONDS,
                () -> {
                    String summaryContent = llmService.generateContent(prompt);
                    T savedEntity = saveAction.apply(summaryContent);

                    if (postAction != null) {
                        postAction.accept(savedEntity);
                    }
                    return savedEntity;
                }).orElseThrow(() -> new BaseException(CommonResponseCode.INTERNAL_SERVER_ERROR)
        );
    }


    // 비동기식 stream 요약글 생성 로직
    public <T> SseEmitter executeStreamSummary(String cooldownKey, String prompt, Function<String, T> saveAction,
                                               Function<T, String> titleExtractor,
                                               Consumer<T> postAction) {
        
        distributedLockFacade.checkAndSetCooldown(cooldownKey, 30);

        SseEmitter sseEmitter = llmStreamProvider.createStreamEmitter(180_000L);
        StringBuilder generatedContent = new StringBuilder();
        // subscribe()가 Disposable을 반환하기 전에 콜백이 실행될 수 있어 Swap으로 구독을 관리
        Disposable.Swap subscription = Disposables.swap();

        // 한 글자씩 sse event로 전송
        try {
            subscription.update(llmService.generateContentStream(prompt)
                .subscribe(
                        parsedText -> {
                            try {
                                sseEmitter.send(SseEmitter.event().name("message").data(parsedText));
                                generatedContent.append(parsedText);
                            } catch (IOException e) {
                                // 전송 실패 후 emitter 종료는 컨테이너가 처리하므로 completeWithError를 호출하지 않음
                                log.info("클라이언트 연결 종료로 스트리밍 중단: {}", cooldownKey);
                                subscription.dispose();
                                distributedLockFacade.deleteCooldownKey(cooldownKey);
                            }
                        },
                        error -> {
                            log.error("LLM Stream Error: ", error);
                            distributedLockFacade.deleteCooldownKey(cooldownKey);
                            sseEmitter.completeWithError(error);
                        },
                        () -> {
                            // 비동기로 제목 생성 및 DB 저장 (스트리밍용 스레드 블로킹 방지)
                            CompletableFuture.supplyAsync(() ->
                                // 콜백
                                saveAction.apply(generatedContent.toString()))
                                    .thenAccept(savedContent -> {
                                            try {
                                                String title = titleExtractor != null ? titleExtractor.apply(savedContent) : null;
                                                sendTitleAndComplete(sseEmitter, title, cooldownKey);

                                                // (DocumentSummary 퀴즈 생성용) 후처리 콜백 비동기 실행
                                                if (postAction != null) {
                                                    CompletableFuture.runAsync(() -> postAction.accept(savedContent));
                                                }
                                            } finally {
                                                distributedLockFacade.deleteCooldownKey(cooldownKey);
                                            }
                                    }).exceptionally(e -> {
                                            log.error("문서 저장 중 에러 발생!", e);
                                            distributedLockFacade.deleteCooldownKey(cooldownKey);
                                            sseEmitter.completeWithError(e);
                                            return null; // 에러 핸들링
                                    });
                        }

                ));
    } catch (Exception e) {
        distributedLockFacade.deleteCooldownKey(cooldownKey);
        sseEmitter.completeWithError(e);
    }
        return sseEmitter;
    }

    // 요약글은 이미 저장된 상태이므로, 전송에 실패해도 예외를 던지지 않아 후처리가 계속 실행되게 한다
    private void sendTitleAndComplete(SseEmitter sseEmitter, String title, String cooldownKey) {
        try {
            if (title != null) {
                sseEmitter.send(SseEmitter.event().name("title").data(title));
            }

            // 모든 데이터 전송 완료 후 스트림 종료
            sseEmitter.complete();
        } catch (IOException | IllegalStateException e) {
            // IllegalStateException: 제목 전송 전에 연결 종료나 만료로 emitter가 이미 종료된 경우
            log.info("요약글 저장 후 제목 전송 실패: {} ({})", cooldownKey, e.getMessage());
        }
    }
}
