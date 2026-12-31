package io.github.heartfire.policytong;

import io.github.heartfire.policytong.config.LocalDependencyGuard;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class PolicyAiAgentApplication {

    public static void main(String[] args) {
        var application = new SpringApplication(PolicyAiAgentApplication.class);
        application.addInitializers(new LocalDependencyGuard());
        application.run(args);
    }

}
