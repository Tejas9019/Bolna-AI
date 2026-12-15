package com.bolna.ai.config;

import java.util.Map;

import com.bolna.ai.telephony.TwilioMediaHandler;
import com.bolna.ai.telephony.TwilioRequests;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;

@Configuration
@EnableWebSocket
@ConditionalOnProperty(name = "bolna.twilio.enabled", havingValue = "true")
class TwilioWebSocketConfig implements WebSocketConfigurer {
    private final TwilioMediaHandler handler;
    private final TwilioRequests requests;

    TwilioWebSocketConfig(TwilioMediaHandler handler, TwilioRequests requests) {
        this.handler = handler;
        this.requests = requests;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, TwilioRequests.MEDIA).addInterceptors(new HandshakeInterceptor() {
            @Override
            public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                    WebSocketHandler handler, Map<String, Object> attributes) {
                if (request.getURI().getRawQuery() == null
                        && requests.validMedia(request.getHeaders().getFirst("X-Twilio-Signature"))) {
                    return true;
                }
                response.setStatusCode(HttpStatus.FORBIDDEN);
                return false;
            }

            @Override
            public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                    WebSocketHandler handler, Exception failure) {
                // The handler owns the lifetime of accepted connections.
            }
        });
    }
}
