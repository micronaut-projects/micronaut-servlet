package io.micronaut.servlet.http.server.jdk.websocket.session;

import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.ServerEndpointConfig;

import java.util.List;

/**
 * Records what the handshake request of the built-in JDK server tells, and adds headers to the handshake response:
 * one of its own, and one the server sets itself, which it keeps.
 */
public class RecordingConfigurator extends ServerEndpointConfig.Configurator {

    static final String HANDSHAKE = "handshake";

    @Override
    public void modifyHandshake(ServerEndpointConfig sec, HandshakeRequest request, HandshakeResponse response) {
        super.modifyHandshake(sec, request, response);
        sec.getUserProperties().put(HANDSHAKE, "uri:" + request.getRequestURI().getPath()
            + ",query:" + request.getQueryString()
            + ",parameters:" + request.getParameterMap().get("x")
            + ",header:" + request.getHeaders().get("X-Test")
            + ",role:" + request.isUserInRole("admin")
            + ",session:" + request.getHttpSession()
            + ",principal:" + request.getUserPrincipal());
        response.getHeaders().put("X-Handshake", List.of("seen"));
        response.getHeaders().put(HandshakeResponse.SEC_WEBSOCKET_ACCEPT, List.of("not the server's"));
    }
}
