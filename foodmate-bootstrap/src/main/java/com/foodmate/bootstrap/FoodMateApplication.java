package com.foodmate.bootstrap;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

/** FoodMate 后端启动入口。 */
@SpringBootApplication(scanBasePackages = "com.foodmate")
public class FoodMateApplication {
    public static void main(String[] args) {
        ConfigurableApplicationContext context =
                SpringApplication.run(FoodMateApplication.class, args);
        if (context.getBean(ApplicationArguments.class).containsOption("nutrition-index-rebuild"))
            System.exit(SpringApplication.exit(context));
    }
}
