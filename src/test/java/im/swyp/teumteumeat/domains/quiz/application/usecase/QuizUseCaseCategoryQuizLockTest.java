package im.swyp.teumteumeat.domains.quiz.application.usecase;

import im.swyp.teumteumeat.domains.category.persistence.entity.Category;
import im.swyp.teumteumeat.domains.categoryDocument.domain.service.CategoryDocumentService;
import im.swyp.teumteumeat.domains.categoryDocument.persistence.entity.CategoryDocument;
import im.swyp.teumteumeat.domains.document.domain.service.DocumentSectionService;
import im.swyp.teumteumeat.domains.document.domain.service.DocumentService;
import im.swyp.teumteumeat.domains.document.domain.service.DocumentSummaryService;
import im.swyp.teumteumeat.domains.goal.domain.constant.Difficulty;
import im.swyp.teumteumeat.domains.goal.domain.service.GoalService;
import im.swyp.teumteumeat.domains.goal.persistence.entity.Goal;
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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// 카테고리 퀴즈 보장(ensureQuizzesAvailable)이 공용 락 + Double-Check 헬퍼로 바뀐 뒤에도
// 동시 요청(퀴즈 프리페치 + 퀴즈 조회 등)에서 부족분만 한 번 생성하는지 확인한다.
// Redis 없이 확인하기 위해 DistributedLockFacade를 JVM 내 ReentrantLock 기반 가짜 락으로 대체한다.
class QuizUseCaseCategoryQuizLockTest {

    private static final long DOCUMENT_ID = 3L;
    private static final long USER_ID = 1L;
    private static final int QUIZ_COUNT = 5;

    private QuizUseCase quizUseCase;
    private final List<Quiz> savedQuizzes = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger generationCount = new AtomicInteger();
    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        QuizService quizService = mock(QuizService.class);
        DistributedLockFacade lockFacade = mock(DistributedLockFacade.class);
        CategoryDocumentService categoryDocumentService = mock(CategoryDocumentService.class);
        GoalService goalService = mock(GoalService.class);

        quizUseCase = spy(new QuizUseCase(
                quizService, new QuizGenerationMetrics(new SimpleMeterRegistry()), lockFacade, categoryDocumentService,
                mock(LLMService.class), mock(QuizMapper.class), new ObjectMapper(), mock(DocumentService.class),
                mock(DocumentSectionService.class), mock(UserService.class), goalService,
                mock(DocumentSummaryService.class)));

        when(lockFacade.tryExecuteWithLock(anyString(), anyLong(), anyLong(), any(TimeUnit.class), any(Supplier.class)))
                .thenAnswer(invocation -> {
                    ReentrantLock lock = locks.computeIfAbsent(invocation.getArgument(0), k -> new ReentrantLock());
                    if (!lock.tryLock(invocation.<Long>getArgument(1), invocation.getArgument(3))) {
                        return Optional.empty();
                    }
                    try {
                        return Optional.ofNullable(((Supplier<Object>) invocation.getArgument(4)).get());
                    } finally {
                        lock.unlock();
                    }
                });

        Category category = Category.builder().name("테스트").path("test/path").description("설명").build();
        CategoryDocument document = CategoryDocument.builder().content("본문").category(category).build();
        Goal goal = Goal.builder().difficulty(Difficulty.EASY).category(category).build();
        when(categoryDocumentService.getDocumentWithCategoryById(DOCUMENT_ID)).thenReturn(document);
        when(goalService.findLatestGoalWithCategory(eq(USER_ID), any())).thenReturn(goal);

        // 안 푼 퀴즈 조회: 지금까지 저장된 퀴즈를 limit만큼 반환
        when(quizService.getUnsolvedQuizzesByAttributes(eq(DOCUMENT_ID), eq(USER_ID), any(), any(), anyInt()))
                .thenAnswer(invocation -> {
                    int limit = invocation.getArgument(4);
                    synchronized (savedQuizzes) {
                        return List.copyOf(savedQuizzes.subList(0, Math.min(limit, savedQuizzes.size())));
                    }
                });

        // 퀴즈 생성(LLM 호출) 흉내: 시간이 걸린 뒤 요청한 개수만큼 저장
        doAnswer(invocation -> {
            generationCount.incrementAndGet();
            Thread.sleep(300);
            int count = invocation.getArgument(2);
            for (int i = 0; i < count; i++) {
                savedQuizzes.add(mock(Quiz.class));
            }
            return null;
        }).when(quizUseCase).createQuizzesForDocument(anyLong(), anyLong(), anyInt());
    }

    @Test
    void 동시에_퀴즈_보장을_요청해도_부족분만_한_번_생성한다() throws Exception {
        savedQuizzes.add(mock(Quiz.class));
        savedQuizzes.add(mock(Quiz.class)); // 5개 중 2개는 이미 있음

        int requestCount = 5;
        ExecutorService executor = Executors.newFixedThreadPool(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<List<Quiz>>> futures = new ArrayList<>();
        for (int i = 0; i < requestCount; i++) {
            futures.add(executor.submit(() -> {
                start.await();
                return quizUseCase.ensureQuizzesAvailable(DOCUMENT_ID, USER_ID, QUIZ_COUNT);
            }));
        }
        start.countDown();
        for (Future<List<Quiz>> future : futures) {
            assertThat(future.get(5, TimeUnit.SECONDS)).hasSize(QUIZ_COUNT);
        }
        executor.shutdown();

        assertThat(generationCount.get()).isEqualTo(1);
        verify(quizUseCase).createQuizzesForDocument(DOCUMENT_ID, USER_ID, 3);
        assertThat(savedQuizzes).hasSize(QUIZ_COUNT);
    }

    @Test
    void 안_푼_퀴즈가_충분하면_생성하지_않는다() {
        for (int i = 0; i < QUIZ_COUNT; i++) {
            savedQuizzes.add(mock(Quiz.class));
        }

        List<Quiz> quizzes = quizUseCase.ensureQuizzesAvailable(DOCUMENT_ID, USER_ID, QUIZ_COUNT);

        assertThat(quizzes).hasSize(QUIZ_COUNT);
        verify(quizUseCase, never()).createQuizzesForDocument(anyLong(), anyLong(), anyInt());
    }
}
