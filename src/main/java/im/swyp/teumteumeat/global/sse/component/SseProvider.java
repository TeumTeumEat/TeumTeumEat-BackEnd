package im.swyp.teumteumeat.global.sse.component;

import im.swyp.teumteumeat.global.sse.dto.EmitterDto;
import im.swyp.teumteumeat.global.sse.dto.SseConnectResponse;
import im.swyp.teumteumeat.global.sse.dto.SseResponse;
import im.swyp.teumteumeat.global.sse.repository.EmitterRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * 실시간 알림(SSE)의 생성 및 전송을 담당하는 컴포넌트
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SseProvider {

    private static final Long DEFAULT_TIMEOUT = 10 * 60 * 1000L; // 10MIN
    private static final String EVENT_NAME_CONNECT = "connect";
    private static final String ID_DELIMITER = ":";

    private final EmitterRepository emitterRepository;

    /**
     * 클라이언트와 서버 간의 SSE 연결을 생성하고 리포지토리에 저장
     */
    public EmitterDto createEmitter(String key) {
        String emitterId = makeTimeIncludeId(key);
        SseEmitter emitter = new SseEmitter(DEFAULT_TIMEOUT);
        emitterRepository.save(emitterId, emitter);

        emitter.onCompletion(() -> emitterRepository.deleteById(emitterId));
        emitter.onTimeout(() -> {
            emitterRepository.deleteById(emitterId);
            // 종료하지 않으면 AsyncRequestTimeoutException이 발생
            emitter.complete();
        });
        emitter.onError((e) -> emitterRepository.deleteById(emitterId));

        // 503 에러를 방지하기 위한 더미 이벤트 전송
        // 연결이 이뤄진 후 하나의 데이터도 전송되지 않는다면, 유효 시간이 끝나면 503이 응답되는 문제가 있음.
        sendToClient(emitter, emitterId, emitterId, EVENT_NAME_CONNECT, SseConnectResponse.connected());

        return new EmitterDto(emitterId, emitter);
    }

    /**
     * 특정 키를 구독 중인 클라이언트에게 이벤트를 전송
     */
    public void sendEvent(String key, String eventName, Object data) {
        // 전송 시점의 ID 생성
        String eventId = key + ID_DELIMITER + System.currentTimeMillis();
        if (closesConnection(data)) {
            // 처리가 끝난 뒤 재연결하면 캐시 대신 최신 상태를 전송하므로 더 이상 필요하지 않음
            emitterRepository.deleteAllEventCacheStartWithById(key + ID_DELIMITER);
        } else {
            // 재연결을 위한 캐시 저장 (Last-Event-Id 사용)
            emitterRepository.saveEventCache(eventId, new SseEvent(eventName, data));
        }

        // 현재 연결된 모든 emitter에 전송
        String searchPrefix = key + ID_DELIMITER;
        Map<String, SseEmitter> emitters = emitterRepository.findAllEmitterStartWithById(searchPrefix);
        emitters.forEach((emitterId, emitter) -> sendToClient(emitter, emitterId, eventId, eventName, data));
    }

    /**
     * 재연결 시 캐시에서 찾아 미전송 데이터 전송
     */
    public boolean recoverEvents(SseEmitter target, String emitterId, String key, String lastEventId) {
        // 해당 유저의 모든 캐시 조회
        String searchPrefix = key + ID_DELIMITER;
        Map<String, Object> events = emitterRepository.findAllEventCacheStartWithById(searchPrefix);
        AtomicBoolean isRecovered = new AtomicBoolean(false);

        // lastEventId보다 나중에 발생한 이벤트만 필터링하여 재전송
        events.entrySet().stream()
                .filter(entry -> lastEventId.compareTo(entry.getKey()) < 0)
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> {
                    String eventId = entry.getKey();
                    SseEvent sseEvent = (SseEvent) entry.getValue();
                    sendToClient(target, emitterId, eventId, sseEvent.name(), sseEvent.data());
                    isRecovered.set(true);
                });

        // 재전송 되었다면 true 반환
        return isRecovered.get();
    }

    /**
     * 인자 목록을 기반으로 고유 Key 생성
     */
    public String generateKey(Object... identifiers) {
        return Arrays.stream(identifiers)
                .map(String::valueOf)
                .collect(Collectors.joining(ID_DELIMITER));
    }

    // 실제 SseEmitter를 통해 데이터를 전송하고, 마지막 이벤트이면 연결을 종료
    public void sendToClient(SseEmitter emitter, String emitterId, String eventId, String eventName, Object data) {
        try {
            emitter.send(SseEmitter.event()
                    .id(eventId)
                    .name(eventName)
                    .data(data)
            );
            if (closesConnection(data)) {
                emitterRepository.deleteById(emitterId);
                emitter.complete();
            }
        } catch (IllegalStateException e) {
            // 구독 직후의 상태 전송과 상태 변경 이벤트가 겹치면 이미 종료된 연결에 전송될 수 있음
            emitterRepository.deleteById(emitterId);
            log.debug("SSE Connection Already Completed. id: {}", emitterId);
        } catch (IOException e) {
            emitterRepository.deleteById(emitterId);
            log.warn("SSE Connection Disconnected. id: {}", emitterId);
        }
    }

    /* HELPER METHOD */
    private boolean closesConnection(Object data) {
        return data instanceof SseResponse response && response.closesConnection();
    }

    private String makeTimeIncludeId(String key) {
        return key + ID_DELIMITER + System.currentTimeMillis();
    }

    private record SseEvent(String name, Object data) {}
}
