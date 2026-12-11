package im.swyp.teumteumeat.domains.userQuiz.application.usecase;

import im.swyp.teumteumeat.domains.categoryDocument.domain.service.CategoryDocumentService;
import im.swyp.teumteumeat.domains.document.domain.service.DocumentSummaryService;
import im.swyp.teumteumeat.domains.document.persistence.entity.DocumentSummary;
import im.swyp.teumteumeat.domains.goal.domain.constant.GoalType;
import im.swyp.teumteumeat.domains.goal.domain.service.GoalService;
import im.swyp.teumteumeat.domains.league.domain.service.SnackHistoryService;
import im.swyp.teumteumeat.domains.quiz.application.mapper.QuizMapper;
import im.swyp.teumteumeat.domains.quiz.application.usecase.QuizUseCase;
import im.swyp.teumteumeat.domains.quiz.domain.constant.QuizResponseCode;
import im.swyp.teumteumeat.domains.quiz.domain.service.QuizService;
import im.swyp.teumteumeat.domains.quiz.persistence.entity.Quiz;
import im.swyp.teumteumeat.domains.user.domain.service.UserService;
import im.swyp.teumteumeat.domains.userQuiz.application.dto.response.QuizSetResponse;
import im.swyp.teumteumeat.domains.userQuiz.application.mapper.UserQuizMapper;
import im.swyp.teumteumeat.domains.userQuiz.domain.service.UserQuizService;
import im.swyp.teumteumeat.global.exception.BaseException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// PDF 퀴즈 조회(GET /user-quizzes, DOCUMENT) 시 최신 요약글의 퀴즈가 아직 없을 때의 동작을 확인한다.
// 클라이언트가 스트리밍 QUIZ-003 fallback 등으로 퀴즈 생성 중에 조회해도, QUIZ-005 대신 생성 완료를 기다려 퀴즈를 받아야 한다.
class UserQuizUseCasePdfQuizFetchTest {

    private static final Long USER_ID = 1L;
    private static final Long DOCUMENT_ID = 3L;
    private static final Long SUMMARY_ID = 10L;

    private QuizService quizService;
    private QuizUseCase quizUseCase;
    private UserQuizUseCase userQuizUseCase;
    private DocumentSummary latestSummary;

    @BeforeEach
    void setUp() {
        quizService = mock(QuizService.class);
        quizUseCase = mock(QuizUseCase.class);
        DocumentSummaryService documentSummaryService = mock(DocumentSummaryService.class);

        userQuizUseCase = new UserQuizUseCase(mock(UserQuizService.class), quizService, quizUseCase,
                mock(UserService.class), mock(QuizMapper.class), mock(GoalService.class),
                mock(CategoryDocumentService.class), documentSummaryService, mock(UserQuizMapper.class),
                mock(SnackHistoryService.class), mock(ApplicationEventPublisher.class));

        latestSummary = mock(DocumentSummary.class);
        when(latestSummary.getId()).thenReturn(SUMMARY_ID);
        when(documentSummaryService.getLatestSummaryByDocumentId(DOCUMENT_ID)).thenReturn(Optional.of(latestSummary));
        when(quizUseCase.calculateQuestionCount(USER_ID)).thenReturn(2);
    }

    @Test
    void 퀴즈가_아직_없으면_생성을_보장한_뒤_퀴즈를_반환한다() {
        when(quizService.getQuizzesByDocumentSummaryId(SUMMARY_ID)).thenReturn(List.of());
        when(quizService.getUnsolvedDocumentQuizzes(eq(SUMMARY_ID), eq(USER_ID), anyInt()))
                .thenReturn(List.of())                                      // 조회 시점: 아직 생성 중
                .thenReturn(List.of(mock(Quiz.class), mock(Quiz.class)));   // 보장 후: 생성 완료

        List<QuizSetResponse> quizzes = userQuizUseCase.getQuizzesForSolving(DOCUMENT_ID, USER_ID, GoalType.DOCUMENT);

        verify(quizUseCase).ensureQuizzesForPdfSummary(DOCUMENT_ID, USER_ID, latestSummary);
        assertThat(quizzes).hasSize(2);
    }

    @Test
    void 보장_후에도_퀴즈가_없으면_기존처럼_QUIZ_005로_응답한다() {
        when(quizService.getQuizzesByDocumentSummaryId(SUMMARY_ID)).thenReturn(List.of());
        when(quizService.getUnsolvedDocumentQuizzes(eq(SUMMARY_ID), eq(USER_ID), anyInt())).thenReturn(List.of());

        assertThatThrownBy(() -> userQuizUseCase.getQuizzesForSolving(DOCUMENT_ID, USER_ID, GoalType.DOCUMENT))
                .isInstanceOf(BaseException.class)
                .extracting(e -> ((BaseException) e).getResponseCode())
                .isEqualTo(QuizResponseCode.QUIZ_GENERATING);
    }

    @Test
    void 안_푼_퀴즈가_있으면_생성을_보장하지_않고_바로_반환한다() {
        when(quizService.getUnsolvedDocumentQuizzes(eq(SUMMARY_ID), eq(USER_ID), anyInt()))
                .thenReturn(List.of(mock(Quiz.class)));

        List<QuizSetResponse> quizzes = userQuizUseCase.getQuizzesForSolving(DOCUMENT_ID, USER_ID, GoalType.DOCUMENT);

        verify(quizUseCase, never()).ensureQuizzesForPdfSummary(anyLong(), anyLong(), any(DocumentSummary.class));
        assertThat(quizzes).hasSize(1);
    }
}
