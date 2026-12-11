package im.swyp.teumteumeat.domains.document.application.usecase;

import im.swyp.teumteumeat.domains.document.application.dto.response.DocumentDetailResponse;
import im.swyp.teumteumeat.domains.document.domain.constant.DocumentResponseCode;
import im.swyp.teumteumeat.domains.document.application.mapper.DocumentMapper;
import im.swyp.teumteumeat.domains.document.domain.service.DocumentSectionService;
import im.swyp.teumteumeat.domains.document.domain.service.DocumentService;
import im.swyp.teumteumeat.domains.document.domain.service.DocumentSummaryService;
import im.swyp.teumteumeat.domains.document.persistence.entity.Document;
import im.swyp.teumteumeat.domains.document.persistence.entity.DocumentSummary;
import im.swyp.teumteumeat.domains.goal.domain.constant.GoalResponseCode;
import im.swyp.teumteumeat.domains.goal.domain.service.GoalService;
import im.swyp.teumteumeat.domains.goal.persistence.entity.Goal;
import im.swyp.teumteumeat.domains.llm.application.component.LlmGenerationTemplate;
import im.swyp.teumteumeat.domains.llm.domain.prompt.DocumentPrompt;
import im.swyp.teumteumeat.domains.quiz.application.usecase.QuizUseCase;
import im.swyp.teumteumeat.domains.quiz.domain.constant.QuizResponseCode;
import im.swyp.teumteumeat.domains.quiz.domain.service.QuizService;
import im.swyp.teumteumeat.domains.quiz.persistence.entity.Quiz;
import im.swyp.teumteumeat.domains.userQuiz.domain.service.UserQuizService;
import im.swyp.teumteumeat.global.annotation.UseCase;
import im.swyp.teumteumeat.global.common.CommonResponseCode;
import im.swyp.teumteumeat.global.exception.BaseException;
import im.swyp.teumteumeat.domains.user.domain.service.UserService;
import im.swyp.teumteumeat.domains.user.persistence.entity.UserEntity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Slf4j
@UseCase
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class DocumentSummaryUseCase {

    private final GoalService goalService;
    private final UserService userService;
    private final UserQuizService userQuizService;
    private final DocumentService documentService;
    private final DocumentSectionService documentSectionService;
    private final DocumentSummaryService documentSummaryService;
    private final QuizUseCase quizUseCase;
    private final QuizService quizService;
    private final LlmGenerationTemplate llmGenerationTemplate;

    // 문서 요약 (학습 시 사용 되는 메서드)
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public DocumentDetailResponse createSummary(Long userId, Long goalId, Long documentId) {
        DocumentGoalContext context = validateAndGetDocumentContext(userId, goalId, documentId);
        Document document = context.document();

        // 최신 요약글의 퀴즈가 아직 없으면(비동기 생성 중 또는 생성 실패) 새 요약글을 만들지 않고,
        // 그 요약글의 퀴즈를 보장한 뒤 그대로 반환한다.
        // (구버전 iOS는 스트리밍 complete 직후 이 API를 호출하므로, 새로 만들면 요약글·퀴즈 세트가 중복 생성됨)
        if (context.pendingSummary().isPresent()) {
            DocumentSummary pendingSummary = context.pendingSummary().get();
            quizUseCase.ensureQuizzesForPdfSummary(document, pendingSummary);

            boolean isFirstTime = !userQuizService.hasSolvedAnyQuizEver(userId);
            return DocumentMapper.toDocumentDetailResponse(document, pendingSummary, false, isFirstTime);
        }

        String sectionContent = documentSectionService.resolveCurrentSectionContent(documentId, context.goal());
        String prompt = String.format(DocumentPrompt.GENERATE_PDF_SUMMARY.getTemplate(), sectionContent);

        String lockKey = "lock:document_summary:generation:" + documentId;

        DocumentSummary documentSummary = llmGenerationTemplate.executeSyncSummary(
                lockKey,
                prompt,
                (generatedContent) -> documentSummaryService.generateTitleAndSaveSummary(documentId, generatedContent),
                (savedSummary) -> quizUseCase.ensureQuizzesForPdfSummary(document, savedSummary)
                );

        boolean isFirstTime = !userQuizService.hasSolvedAnyQuizEver(userId);

        return DocumentMapper.toDocumentDetailResponse(document, documentSummary, false, isFirstTime);
    }

    // Stream 분리 (템플릿 콜백 패턴)
    // 비동기식 요약글 생성 (스트리밍)
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public SseEmitter createSummaryStream(Long userId, Long goalId, Long documentId) {
        DocumentGoalContext context = validateAndGetDocumentContext(userId, goalId, documentId);
        Document document = context.document();

        // 최신 요약글의 퀴즈가 아직 생성 중이면 새 요약글을 만들지 않는다 (클라이언트는 QUIZ-003으로 기존 요약글 조회)
        // 생성 중이 아닌데 퀴즈가 없는 경우(생성 실패)는 기존처럼 새 요약글 생성을 허용한다
        if (context.pendingSummary().isPresent()
                && quizUseCase.isGeneratingPdfQuizzes(context.pendingSummary().get().getId())) {
            throw new BaseException(QuizResponseCode.UNSOLVED_QUIZ_EXISTS);
        }

        String sectionContent = documentSectionService.resolveCurrentSectionContent(documentId, context.goal());
        String llmPrompt = String.format(DocumentPrompt.GENERATE_PDF_SUMMARY.getTemplate(), sectionContent);

        String cooldownKey = "cooldown:document_summary:generation:" + documentId;

        return llmGenerationTemplate.executeStreamSummary(
                cooldownKey,
                llmPrompt,
                (generatedContent) -> documentSummaryService.generateTitleAndSaveSummary(documentId, generatedContent),
                (savedSummary) -> savedSummary.getTitle(),
                (savedSummary) -> {
                    try {
                        log.info("백그라운드에서 퀴즈 생성 시작 (문서 ID: {})", documentId);
                        quizUseCase.ensureQuizzesForPdfSummary(document, savedSummary);
                        log.info("백그라운드 퀴즈 생성 완료 (문서 ID: {})", documentId);
                    } catch (Exception e) {
                        log.error("비동기 퀴즈 생성 중 에러 (문서 ID: {})", documentId, e);
                    }
                });
    }

    @Transactional
    public DocumentDetailResponse getSummaryForView(Long userId, Long goalId, Long documentId) {
        Goal goal = goalService.getGoalById(goalId);
        goal.validateOwner(userId);

        // 조회 시에는 완료되거나 만료된 목표여도 기존 데이터 조회를 허용합니다.

        boolean isFirstTime = !userQuizService.hasSolvedAnyQuizEver(userId);
        Document document = documentService.getDocumentById(documentId);
        document.validateOwner(userId);

        if (document.getRawContent() == null || document.getRawContent().trim().isEmpty()) {
            throw new BaseException(DocumentResponseCode.DOCUMENT_NOT_READY);
        }

        UserEntity user = userService.getUserById(userId);
        boolean outOfQuota = !user.canSolveDailyQuiz();
        boolean hasSolvedToday = outOfQuota;

        // 단순 조회 로직: 가장 최신의 요약글 찾아서 반환 (자동 생성 x)
        Optional<DocumentSummary> latestSummaryOpt = documentSummaryService.getLatestSummaryByDocumentId(documentId);
        DocumentSummary summary = latestSummaryOpt.orElseThrow(() -> new BaseException(CommonResponseCode.NOT_FOUND));

        return DocumentMapper.toDocumentDetailResponse(document, summary, hasSolvedToday, isFirstTime);
    }

    private void validateGoal(Goal goal) {
        // Goal 달성 확인
        if (goal.isCompleted()) {
            throw new BaseException(GoalResponseCode.GOAL_COMPLETED);
        }
    }

    // 할당량과 안 푼 요약글을 검증하고, 퀴즈가 아직 없는 최신 요약글(비동기 생성 중 또는 생성 실패)이 있으면 반환
    private Optional<DocumentSummary> checkQuotaAndUnsolvedQuizzes(Long userId, Long documentId) {
        UserEntity user = userService.getUserById(userId);

        if (!user.canSolveDailyQuiz()) {
            throw new BaseException(QuizResponseCode.TODAY_QUOTA_EXCEEDED);
        }

        Optional<DocumentSummary> latestSummaryOpt = documentSummaryService.getLatestSummaryByDocumentId(documentId);
        if (latestSummaryOpt.isPresent()) {
            DocumentSummary latestSummary = latestSummaryOpt.get();

            // 생성된 퀴즈가 아예 없는 경우 (생성 실패 또는 비동기 지연 등): 예외 대신 호출 측에서 처리하도록 반환
            List<Quiz> generatedQuizzes = quizService.getQuizzesByDocumentSummaryId(latestSummary.getId());
            if (generatedQuizzes.isEmpty()) {
                return Optional.of(latestSummary);
            }


            // 세션이 없는 흐름(NOT_SUPPORTED)에서 호출되므로 lazy proxy 접근 대신 exists 쿼리로 확인
            boolean isConsumed = userQuizService.hasSolvedSummaryQuiz(userId, latestSummary.getId());

            // 에러: 생성된 퀴즈가 있지만 요약글 생성 요청 시
            if (!isConsumed) {
                throw new BaseException(QuizResponseCode.UNSOLVED_QUIZ_EXISTS);
            }
        }
        return Optional.empty();
    }

    // 퀴즈 풀이 여부 검증 및 Document/Goal 반환
    private DocumentGoalContext validateAndGetDocumentContext(Long userId, Long goalId, Long documentId) {
        Goal goal = goalService.getGoalById(goalId);
        goal.validateOwner(userId);
        validateGoal(goal);

        Document document = documentService.getDocumentById(documentId);
        document.validateOwner(userId);

        Optional<DocumentSummary> pendingSummary = checkQuotaAndUnsolvedQuizzes(userId, documentId);
        return new DocumentGoalContext(document, goal, pendingSummary);
    }

    // pendingSummary: 퀴즈가 아직 없는 최신 요약글 (없으면 empty)
    private record DocumentGoalContext(Document document, Goal goal, Optional<DocumentSummary> pendingSummary) {
    }
}
