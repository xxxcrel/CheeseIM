package com.cheeseocean.im.postdesk.filter;

import com.cheeseocean.im.postdesk.exception.HttpErrorMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.NonNull;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 为 HTTP 请求建立有界 {@code requestId} MDC 上下文，并在退出路径恢复调用线程原有 MDC 状态。
 *
 * @author xxxcrel
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RequestIdMdcFilter extends OncePerRequestFilter {

    /** MDC 关联键名称，仅用于日志与链路追踪。 */
    public static final String MDC_REQUEST_ID_KEY = "requestId";

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain) throws ServletException, IOException {
        String requestId = HttpErrorMapper.resolveRequestId(request);
        String previous = MDC.get(MDC_REQUEST_ID_KEY);
        MDC.put(MDC_REQUEST_ID_KEY, requestId);
        response.setHeader(HttpErrorMapper.REQUEST_ID_HEADER, requestId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            if (previous == null) {
                MDC.remove(MDC_REQUEST_ID_KEY);
            } else {
                MDC.put(MDC_REQUEST_ID_KEY, previous);
            }
        }
    }
}
