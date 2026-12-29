package im.swyp.teumteumeat.domains.document.application.usecase;

import im.swyp.teumteumeat.domains.document.domain.constant.FileStatus;
import im.swyp.teumteumeat.domains.document.domain.service.DocumentNotificationService;
import im.swyp.teumteumeat.domains.document.domain.service.DocumentService;
import im.swyp.teumteumeat.domains.document.persistence.entity.Document;
import im.swyp.teumteumeat.domains.goal.domain.service.GoalService;
import im.swyp.teumteumeat.domains.goal.persistence.entity.Goal;
import im.swyp.teumteumeat.domains.user.domain.service.UserService;
import im.swyp.teumteumeat.domains.user.persistence.entity.UserEntity;
import im.swyp.teumteumeat.global.sse.component.SseProvider;
import im.swyp.teumteumeat.global.sse.repository.InMemoryEmitterRepository;
import im.swyp.teumteumeat.global.sse.service.NotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

// 문서 처리가 이미 끝났거나 구독 도중에 끝나도 SSE 연결이 만료될 때까지 남지 않는지 확인
class DocumentUseCaseSubscribeTest {

    private static final Long USER_ID = 1L;
    private static final Long GOAL_ID = 2L;
    private static final Long DOCUMENT_ID = 3L;

    private DocumentService documentService;
    private DocumentUseCase documentUseCase;

    @BeforeEach
    void setUp() {
        documentService = mock(DocumentService.class);
        GoalService goalService = mock(GoalService.class);
        Goal goal = mock(Goal.class);
        when(goalService.getGoalById(GOAL_ID)).thenReturn(goal);

        NotificationService notificationService =
                new NotificationService(new SseProvider(new InMemoryEmitterRepository()));
        documentUseCase = new DocumentUseCase(documentService, mock(UserService.class), goalService,
                notificationService, new DocumentNotificationService(notificationService),
                mock(ApplicationEventPublisher.class));
    }

    @Test
    void 이미_처리가_끝난_문서를_구독하면_연결을_종료한다() {
        Document completed = document(FileStatus.COMPLETED);
        when(documentService.getDocumentById(DOCUMENT_ID)).thenReturn(completed);

        SseEmitter emitter = documentUseCase.subscribe(USER_ID, GOAL_ID, DOCUMENT_ID, null);

        assertCompleted(emitter);
    }

    @Test
    void 처리가_끝난_뒤_재연결해도_연결을_종료한다() {
        Document completed = document(FileStatus.COMPLETED);
        when(documentService.getDocumentById(DOCUMENT_ID)).thenReturn(completed);

        SseEmitter emitter = documentUseCase.subscribe(USER_ID, GOAL_ID, DOCUMENT_ID, "1:3:0");

        assertCompleted(emitter);
    }

    @Test
    void 인가_확인과_구독_등록_사이에_처리가_끝나도_최신_상태를_전송한다() {
        Document pending = document(FileStatus.PENDING);
        Document completed = document(FileStatus.COMPLETED);
        when(documentService.getDocumentById(DOCUMENT_ID)).thenReturn(pending, completed);

        SseEmitter emitter = documentUseCase.subscribe(USER_ID, GOAL_ID, DOCUMENT_ID, null);

        assertCompleted(emitter);
    }

    // 트랜잭션 안에서는 다시 조회해도 영속성 컨텍스트의 이전 상태가 반환됨
    @Test
    void 구독은_트랜잭션_없이_실행한다() throws NoSuchMethodException {
        Transactional transactional = DocumentUseCase.class
                .getMethod("subscribe", Long.class, Long.class, Long.class, String.class)
                .getAnnotation(Transactional.class);

        assertThat(transactional).isNotNull();
        assertThat(transactional.propagation()).isEqualTo(Propagation.NOT_SUPPORTED);
    }

    private static void assertCompleted(SseEmitter emitter) {
        assertThatThrownBy(() -> emitter.send("data"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already completed");
    }

    private static Document document(FileStatus status) {
        UserEntity user = mock(UserEntity.class);
        when(user.getId()).thenReturn(USER_ID);
        Document document = mock(Document.class);
        when(document.getId()).thenReturn(DOCUMENT_ID);
        when(document.getUser()).thenReturn(user);
        when(document.getStatus()).thenReturn(status);
        return document;
    }
}
