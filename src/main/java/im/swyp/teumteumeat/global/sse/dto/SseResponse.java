package im.swyp.teumteumeat.global.sse.dto;

public interface SseResponse {
    String getStatus();

    // 이후 전송할 이벤트가 없어 연결을 종료해도 되는지 여부 (JSON에 포함되지 않도록 is/get 접두사를 쓰지 않음)
    default boolean closesConnection() {
        return false;
    }
}
