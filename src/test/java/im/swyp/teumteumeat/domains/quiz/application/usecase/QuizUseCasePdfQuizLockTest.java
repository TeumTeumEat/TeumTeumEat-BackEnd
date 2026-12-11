package im.swyp.teumteumeat.domains.quiz.application.usecase;

import im.swyp.teumteumeat.domains.categoryDocument.domain.service.CategoryDocumentService;
import im.swyp.teumteumeat.domains.document.domain.service.DocumentSectionService;
import im.swyp.teumteumeat.domains.document.domain.service.DocumentService;
import im.swyp.teumteumeat.domains.document.domain.service.DocumentSummaryService;
import im.swyp.teumteumeat.domains.document.persistence.entity.Document;
import im.swyp.teumteumeat.domains.document.persistence.entity.DocumentSummary;
import im.swyp.teumteumeat.domains.goal.domain.service.GoalService;
import im.swyp.teumteumeat.domains.llm.domain.service.LLMService;
import im.swyp.teumteumeat.domains.quiz.application.component.QuizGenerationMetrics;
import im.swyp.teumteumeat.domains.quiz.application.mapper.QuizMapper;
import im.swyp.teumteumeat.domains.quiz.domain.service.QuizService;
import im.swyp.teumteumeat.domains.quiz.persistence.entity.Quiz;
import im.swyp.teumteumeat.domains.user.domain.service.UserService;
import im.swyp.teumteumeat.global.component.DistributedLockFacade;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// 요약글(summaryId) 단위 PDF 퀴즈 생성 락 + Double-Check 동작을 확인한다.
// 스트리밍 직후 비동기 생성과 동기 요약글 API가 같은 요약글을 두고 동시에 들어와도 퀴즈 세트는 한 번만 생성되어야 한다.
// Redis 없이 확인하기 위해 DistributedLockFacade를 JVM 내 ReentrantLock 기반 가짜 락으로 대체하고,
// 실제 LLM 호출 대신 createQuizzesForPdfDocument를 지연 + 저장 흉내로 대체한다.
class QuizUseCasePdfQuizLockTest {

    private static final long SUMMARY_ID = 10L;

    private QuizService quizService;
    private QuizUseCase quizUseCase;
    private Document document;
    private DocumentSummary summary;

    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final AtomicReference<List<Quiz>> savedQuizzes = new AtomicReference<>(List.of());
    private final AtomicInteger generationCount = new AtomicInteger();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        quizService = mock(QuizService.class);
        DistributedLockFacade lockFacade = mock(DistributedLockFacade.class);

        quizUseCase = spy(new QuizUseCase(
                quizService, new QuizGenerationMetrics(new SimpleMeterRegistry()), lockFacade,
                mock(CategoryDocumentService.class), mock(LLMService.class), mock(QuizMapper.class), new ObjectMapper(),
                mock(DocumentService.class), mock(DocumentSectionService.class), mock(UserService.class),
                mock(GoalService.class), mock(DocumentSummaryService.class)));

        // 가짜 분산 락: 같은 키는 한 번에 한 스레드만 실행, 나머지는 waitTime 동안 대기
        when(lockFacade.tryExecuteWithLock(anyString(), anyLong(), anyLong(), any(TimeUnit.class), any(Supplier.class)))
                .thenAnswer(invocation -> {
                    ReentrantLock lock = locks.computeIfAbsent(invocation.getArgument(0), k -> new ReentrantLock());
                    long waitTime = invocation.getArgument(1);
                    TimeUnit unit = invocation.getArgument(3);
                    if (!lock.tryLock(waitTime, unit)) {
                        return Optional.empty();
                    }
                    try {
                        return Optional.ofNullable(((Supplier<Object>) invocation.getArgument(4)).get());
                    } finally {
                        lock.unlock();
                    }
                });
        when(lockFacade.isLocked(anyString())).thenAnswer(invocation -> {
            ReentrantLock lock = locks.get(invocation.<String>getArgument(0));
            return lock != null && lock.isLocked();
        });

        when(quizService.getQuizzesByDocumentSummaryId(SUMMARY_ID)).thenAnswer(invocation -> savedQuizzes.get());

        document = mock(Document.class);
        summary = mock(DocumentSummary.class);
        when(summary.getId()).thenReturn(SUMMARY_ID);

        // 퀴즈 생성(LLM 호출) 흉내: 시간이 걸린 뒤 퀴즈 세트를 저장
        doAnswer(invocation -> {
            generationCount.incrementAndGet();
            Thread.sleep(300);
            savedQuizzes.set(List.of(mock(Quiz.class), mock(Quiz.class)));
            return null;
        }).when(quizUseCase).createQuizzesForPdfDocument(any(), any());
    }

    @Test
    void 같은_요약글에_동시에_퀴즈_보장을_요청해도_퀴즈_세트는_한_번만_생성된다() throws Exception {
        int requestCount = 5; // 스트리밍 비동기 생성 1 + 동기 API 재호출 등
        ExecutorService executor = Executors.newFixedThreadPool(requestCount);
        CountDownLatch start = new CountDownLatch(1);

        List<Future<?>> futures = new java.util.ArrayList<>();
        for (int i = 0; i < requestCount; i++) {
            futures.add(executor.submit(() -> {
                start.await();
                quizUseCase.ensureQuizzesForPdfSummary(document, summary);
                return null;
            }));
        }
        start.countDown();
        for (Future<?> future : futures) {
            future.get(5, TimeUnit.SECONDS);
        }
        executor.shutdown();

        assertThat(generationCount.get()).isEqualTo(1);
        // 늦게 온 요청도 앞선 생성이 끝난 뒤에 반환되므로, 반환 시점에는 퀴즈가 존재한다
        assertThat(savedQuizzes.get()).isNotEmpty();
    }

    @Test
    void 퀴즈가_이미_있으면_락을_잡지_않고_생성하지_않는다() {
        savedQuizzes.set(List.of(mock(Quiz.class)));

        quizUseCase.ensureQuizzesForPdfSummary(document, summary);

        assertThat(generationCount.get()).isZero();
        verify(quizUseCase, never()).createQuizzesForPdfDocument(any(), any());
    }

    @Test
    void 퀴즈를_생성하는_동안에만_생성_중으로_판단한다() throws Exception {
        assertThat(quizUseCase.isGeneratingPdfQuizzes(SUMMARY_ID)).isFalse();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> generating = executor.submit(() -> quizUseCase.ensureQuizzesForPdfSummary(document, summary));

        // 생성(300ms)이 진행 중인 시점
        Thread.sleep(100);
        assertThat(quizUseCase.isGeneratingPdfQuizzes(SUMMARY_ID)).isTrue();

        generating.get(5, TimeUnit.SECONDS);
        executor.shutdown();
        assertThat(quizUseCase.isGeneratingPdfQuizzes(SUMMARY_ID)).isFalse();
        verify(quizUseCase).createQuizzesForPdfDocument(eq(document), eq(summary));
    }
}
