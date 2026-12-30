package com.team.briefing.config;

import com.team.briefing.web.JsonErrorReportValve;
import org.apache.catalina.core.StandardHost;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Embedded Tomcat customizations:
 * <ul>
 *   <li>Mounts {@link JsonErrorReportValve} on the Host so errors raised before Spring MVC
 *       (for example malformed URIs rejected by the HTTP parser) are rendered as the
 *       unified JSON error envelope instead of Tomcat's default HTML report page.</li>
 *   <li>Enables {@code allowTrace} on the connector only so that {@code TRACE} requests
 *       reach {@code AuthOriginFilter}, which rejects every {@code TRACE} with the JSON
 *       error envelope and never forwards it to Spring MVC / the Servlet. Tomcat's default
 *       {@code allowTrace=false} would reject {@code TRACE} at the connector with a 405 and
 *       an empty body (not a JSON envelope). Because the filter intercepts all TRACE
 *       requests before any servlet, the Servlet container's header-echoing TRACE handling
 *       is never invoked (no cross-site tracing / TRACE reflection).</li>
 * </ul>
 */
@Configuration
public class TomcatErrorConfig {

    @Bean
    public WebServerFactoryCustomizer<TomcatServletWebServerFactory> tomcatJsonErrorAndTraceCustomizer() {
        return factory -> {
            factory.addConnectorCustomizers(connector -> connector.setAllowTrace(true));
            factory.addContextCustomizers(context -> {
                if (context.getParent() instanceof StandardHost host) {
                    host.setErrorReportValveClass(JsonErrorReportValve.class.getName());
                }
            });
        };
    }
}
