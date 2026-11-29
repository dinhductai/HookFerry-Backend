package io.github.dinhductai.hookferry.ingestion.intake;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.cors.CorsUtils;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Answers a CORS preflight with 405, as FR-12 answers every method other than POST. Spring MVC handles a preflight
 * ({@code OPTIONS} with {@code Origin} and {@code Access-Control-Request-Method}) in its own handler, without calling
 * the webhook controller, and would answer 200; it still runs the interceptors of the matched route, so the refusal
 * sits here. No CORS is configured: Ingestion serves no browser, and no {@code Access-Control-*} header is sent.
 */
@Configuration(proxyBeanMethods = false)
class PreflightRefusal implements WebMvcConfigurer, HandlerInterceptor {

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws HttpRequestMethodNotSupportedException {
        if (CorsUtils.isPreFlightRequest(request)) {
            throw new HttpRequestMethodNotSupportedException(request.getMethod(), List.of(HttpMethod.POST.name()));
        }
        return true;
    }
}
