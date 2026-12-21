package io.github.heartfire.policytong.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 深度分析等账号功能要求已登录会话，游客只访问公开问答。 */
@Configuration
public class PolicyFeatureAccessConfig implements WebMvcConfigurer {
    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new LoginRequired())
                .addPathPatterns("/ai/research/**", "/ai/preparation/**", "/ai/files/**", "/ai/observability/**",
                        "/ai/conversations/**", "/ai/favorites/**", "/ai/feedback/**", "/ai/profile/**");
        registry.addInterceptor(new CsrfRequired())
                .addPathPatterns("/ai/conversations/**", "/ai/favorites/**", "/ai/feedback/**", "/ai/profile/**", "/ai/kbs/**");
        registry.addInterceptor(new AdminRequired())
                .addPathPatterns("/ai/admin/**");
    }

    /** 管理后台仅管理员可访问：未登录 401，非管理员 403。 */
    public static final class AdminRequired implements HandlerInterceptor {
        @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
            if ("OPTIONS".equals(request.getMethod())) return true;
            var principal = request.getUserPrincipal();
            if (principal == null) {
                response.setStatus(401);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("{\"code\":\"LOGIN_REQUIRED\",\"message\":\"请先登录\"}");
                return false;
            }
            if (principal instanceof io.github.heartfire.policytong.policy.auth.AuthPrincipal auth && auth.isAdmin()) return true;
            response.setStatus(403);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":\"ADMIN_REQUIRED\",\"message\":\"需要管理员权限\"}");
            return false;
        }
    }

    /** 账号数据写接口要求自定义确认头，配合 SameSite Cookie 降低 CSRF 风险。 */
    public static final class CsrfRequired implements HandlerInterceptor {
        @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
            String method = request.getMethod();
            if ("GET".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method)
                    || "1".equals(request.getHeader("X-Policy-Request"))) return true;
            response.setStatus(403);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":\"CSRF_CHECK_FAILED\",\"message\":\"请求缺少确认标记\"}");
            return false;
        }
    }

    public static final class LoginRequired implements HandlerInterceptor {
        @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
            if ("OPTIONS".equals(request.getMethod()) || request.getUserPrincipal() != null) return true;
            response.setStatus(401);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":\"LOGIN_REQUIRED\",\"message\":\"此功能需要登录，请先登录账号\"}");
            return false;
        }
    }
}
