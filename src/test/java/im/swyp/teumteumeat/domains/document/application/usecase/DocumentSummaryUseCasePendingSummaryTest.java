package im.swyp.teumteumeat.domains.document.application.usecase;

import im.swyp.teumteumeat.domains.document.application.dto.response.DocumentDetailResponse;
import im.swyp.teumteumeat.domains.document.domain.service.DocumentSectionService;
import im.swyp.teumteumeat.domains.document.domain.service.DocumentService;
import im.swyp.teumteumeat.domains.document.domain.service.DocumentSummaryService;
import im.swyp.teumteumeat.domains.document.persistence.entity.Document;
import im.swyp.teumteumeat.domains.document.persistence.entity.DocumentSummary;
import im.swyp.teumteumeat.domains.goal.domain.service.GoalService;
import im.swyp.teumteumeat.domains.goal.persistence.entity.Goal;
import im.swyp.teumteumeat.domains.llm.application.component.LlmGenerationTemplate;
import im.swyp.teumteumeat.domains.quiz.application.usecase.QuizUseCase;
import im.swyp.teumteumeat.domains.quiz.domain.constant.QuizResponseCode;
import im.swyp.teumteumeat.domains.quiz.domain.service.QuizService;
import im.swyp.teumteumeat.domains.quiz.persistence.entity.Quiz;
import im.swyp.teumteumeat.domains.user.domain.service.UserService;
import im.swyp.teumteumeat.domains.user.persistence.entity.UserEntity;
import im.swyp.teumteumeat.domains.userQuiz.domain.service.UserQuizService;
import im.swyp.teumteumeat.global.exception.BaseException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

// 최신 요약글에 퀴즈가 아직 없을 때(비동기 생성 중 또는 생성 실패) 요약글 생성 API의 동작을 확인한다.
// 구버전 iOS는 스트리밍 complete 직후 동기 API(POST /summary)를 호출하므로,
// 이때 새 요약글을 만들지 않고 기존 요약글의 퀴즈를 보장해 돌려줘야 중복 생성이 생기지 않는다.
class DocumentSummaryUseCasePendingSummaryTest {

    private static final Long USER_ID = 1L;
    private static final Long GOAL_ID = 2L;
    private static final Long DOCUMENT_ID = 3L;
    private static final Long LATEST_SUMMARY_ID = 10L;

    private UserQuizService userQuizService;
    private DocumentSummaryService documentSummaryService;
    private QuizUseCase quizUseCase;
    private QuizService quizService;
    private LlmGenerationTemplate llmGenerationTemplate;
    private DocumentSummaryUseCase documentSummaryUseCase;

    private Document document;
    private DocumentSummary latestSummary;

    @BeforeEach
    void setUp() {
        GoalService goalService = mock(GoalService.class);
        UserService userService = mock(UserService.class);
        userQuizService = mock(UserQuizService.class);
        DocumentService documentService = mock(DocumentService.class);
        DocumentSectionService documentSectionService = mock(DocumentSectionService.class);
        documentSummaryService = mock(DocumentSummaryService.class);
        quizUseCase = mock(QuizUseCase.class);
        quizService = mock(QuizService.class);
        llmGenerationTemplate = mock(LlmGenerationTemplate.class);

        documentSummaryUseCase = new DocumentSummaryUseCase(goalService, userService, userQuizService,
                documentService, documentSectionService, documentSummaryService, quizUseCase, quizService,
                llmGenerationTemplate);

        Goal goal = mock(Goal.class);
        document = mock(Document.class);
        UserEntity user = mock(UserEntity.class);
        latestSummary = mock(DocumentSummary.class);

        when(goalService.getGoalById(GOAL_ID)).thenReturn(goal);
        when(documentService.getDocumentById(DOCUMENT_ID)).thenReturn(document);
        when(userService.getUserById(USER_ID)).thenReturn(user);
        when(user.canSolveDailyQuiz()).thenReturn(true);
        when(document.getId()).thenReturn(DOCUMENT_ID);
        when(latestSummary.getId()).thenReturn(LATEST_SUMMARY_ID);
        when(documentSummaryService.getLatestSummaryByDocumentId(DOCUMENT_ID)).thenReturn(Optional.of(latestSummary));
        when(documentSectionService.resolveCurrentSectionContent(any(), any())).thenReturn("본문");
    }

    @Test
    void 동기_API_최신_요약글에_퀴즈가_없으면_새로_만들지_않고_기존_요약글의_퀴즈를_보장해_반환한다() {
        when(quizService.getQuizzesByDocumentSummaryId(LATEST_SUMMARY_ID)).thenReturn(List.of());

        DocumentDetailResponse response = documentSummaryUseCase.createSummary(USER_ID, GOAL_ID, DOCUMENT_ID);

        verify(quizUseCase).ensureQuizzesForPdfSummary(eq(document), eq(latestSummary));
        verifyNoInteractions(llmGenerationTemplate);
        assertThat(response.documentSummaryId()).isEqualTo(LATEST_SUMMARY_ID);
    }

    @Test
    void 동기_API_최신_요약글의_퀴즈를_안_풀었으면_기존처럼_QUIZ_003으로_거절한다() {
        when(quizService.getQuizzesByDocumentSummaryId(LATEST_SUMMARY_ID)).thenReturn(List.of(mock(Quiz.class)));
        when(userQuizService.hasSolvedSummaryQuiz(USER_ID, LATEST_SUMMARY_ID)).thenReturn(false);

        assertThatThrownBy(() -> documentSummaryUseCase.createSummary(USER_ID, GOAL_ID, DOCUMENT_ID))
                .isInstanceOf(BaseException.class)
                .extracting(e -> ((BaseException) e).getResponseCode())
                .isEqualTo(QuizResponseCode.UNSOLVED_QUIZ_EXISTS);
        verifyNoInteractions(llmGenerationTemplate);
    }

    @Test
    void 스트리밍_최신_요약글의_퀴즈가_생성_중이면_새_요약글을_만들지_않고_QUIZ_003으로_거절한다() {
        when(quizService.getQuizzesByDocumentSummaryId(LATEST_SUMMARY_ID)).thenReturn(List.of());
        when(quizUseCase.isGeneratingPdfQuizzes(LATEST_SUMMARY_ID)).thenReturn(true);

        assertThatThrownBy(() -> documentSummaryUseCase.createSummaryStream(USER_ID, GOAL_ID, DOCUMENT_ID))
                .isInstanceOf(BaseException.class)
                .extracting(e -> ((BaseException) e).getResponseCode())
                .isEqualTo(QuizResponseCode.UNSOLVED_QUIZ_EXISTS);
        verifyNoInteractions(llmGenerationTemplate);
    }

    @Test
    void 스트리밍_최신_요약글의_퀴즈_생성이_실패해_없으면_기존처럼_새_요약글_생성을_허용한다() {
        when(quizService.getQuizzesByDocumentSummaryId(LATEST_SUMMARY_ID)).thenReturn(List.of());
        when(quizUseCase.isGeneratingPdfQuizzes(LATEST_SUMMARY_ID)).thenReturn(false);

        documentSummaryUseCase.createSummaryStream(USER_ID, GOAL_ID, DOCUMENT_ID);

        verify(llmGenerationTemplate).executeStreamSummary(anyString(), anyString(), any(), any(), any());
    }
}
