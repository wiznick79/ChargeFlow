package dev.chargeflow.gateway.config;

import dev.chargeflow.gateway.ocpp.StationSecretStore;
import dev.chargeflow.gateway.ws.OcppWebSocketHandler;
import dev.chargeflow.gateway.ws.StationHandshakeInterceptor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final GatewayProperties properties;
    private final OcppWebSocketHandler handler;
    private final StationSecretStore secrets;

    public WebSocketConfig(GatewayProperties properties, OcppWebSocketHandler handler, StationSecretStore secrets) {
        this.properties = properties;
        this.handler = handler;
        this.secrets = secrets;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/ocpp/*")
                .addInterceptors(new StationHandshakeInterceptor(properties.stationIdPattern(),
                        properties.stationAuth().enabled(), secrets))
                .setAllowedOrigins("*"); // stations are not browsers; there is no Origin to check
    }

    /** OCPP messages are small; reject anything larger than 64 KiB instead of buffering it. */
    @Bean
    ServletServerContainerFactoryBean webSocketContainer() {
        var container = new ServletServerContainerFactoryBean();
        container.setMaxTextMessageBufferSize(64 * 1024);
        return container;
    }
}
