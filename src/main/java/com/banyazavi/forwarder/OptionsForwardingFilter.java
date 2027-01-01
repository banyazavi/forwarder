package com.banyazavi.forwarder;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Spring answers OPTIONS requests, CORS pre-flight ones included, before any controller; here the
 * target must do it.
 */
@Component
@RequiredArgsConstructor
public class OptionsForwardingFilter implements WebFilter {

  private final ForwarderController forwarder;

  @Override
  public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
    ServerHttpRequest request = exchange.getRequest();
    // "OPTIONS *" is about this server and has no path to forward
    return request.getMethod() == HttpMethod.OPTIONS && request.getURI().getRawPath()
        .startsWith("/") ? forwarder.forwardRequest(request, exchange.getResponse())
        : chain.filter(exchange);
  }
}
