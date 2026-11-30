package cn.travelcopilot;

import jakarta.servlet.*;
import jakarta.servlet.http.*;

import org.slf4j.*;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.util.UUID;

/** 每次HTTP请求生成服务端追踪号；只记录白名单路由模板及耗时，不记录查询串、令牌或正文。 */
@Component
public class RequestTraceFilter extends OncePerRequestFilter {
    private static final Logger LOG = LoggerFactory.getLogger(RequestTraceFilter.class);

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String traceId = UUID.randomUUID().toString();
        String previous = MDC.get("traceId");
        MDC.put("traceId", traceId);
        response.setHeader("X-Trace-Id", traceId);
        long startedNanos = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            Object route = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            if (!request.isAsyncStarted() && route != null && !"/api/health".equals(route)) {
                LOG.info(
                        "http traceId={} method={} route={} status={} elapsedMs={}",
                        traceId,
                        request.getMethod(),
                        route,
                        response.getStatus(),
                        (System.nanoTime() - startedNanos) / 1_000_000);
            }
            if (previous == null) MDC.remove("traceId");
            else MDC.put("traceId", previous);
        }
    }
}
