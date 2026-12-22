package com.foodmate.bootstrap.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** 固化 Compose 与 Java 镜像的 Java-only 部署入口，防止旧 Runtime 重新进入生产链路。 */
class JavaOnlyDeploymentBoundaryTest {
    private static final String[] RETIRED_RUNTIME_MARKERS = {
        "agent-runtime", "agent-stub", "python", "langgraph", "rocketmq-proxy"
    };

    @Test
    void composeUsesJavaApplicationWithoutRetiredRuntime() throws IOException {
        String compose = normalizeLineEndings(readProjectFile("docker", "compose.yml"));
        assertThat(compose).contains("  foodmate:\n");
        assertThat(compose).contains("dockerfile: docker/java.Dockerfile");
        assertThat(compose).doesNotContain("9002:9000");
        assertThat(lowerCase(compose)).doesNotContain(RETIRED_RUNTIME_MARKERS);
    }

    @Test
    void javaImageBuildsAndRunsTheBootstrapJar() throws IOException {
        String dockerfile = readProjectFile("docker", "java.Dockerfile");
        assertThat(dockerfile)
                .contains("maven:3.9.11-eclipse-temurin-21")
                .contains(
                        "mvn -B -pl foodmate-bootstrap -am -DskipTests -Palibaba-code-style verify")
                .contains("find . -type f -name '*.java' -exec sed -i 's/\\r$//' {} +")
                .contains("for attempt in 1 2 3")
                .contains("eclipse-temurin:21-jre")
                .contains("ENTRYPOINT [\"java\", \"-jar\", \"/app/foodmate.jar\"]");
        assertThat(lowerCase(dockerfile)).doesNotContain(RETIRED_RUNTIME_MARKERS);
    }

    @Test
    void operationalPowerShellScriptsDoNotInvokeRetiredRuntime() throws IOException {
        List<Path> scripts = new ArrayList<>();
        for (String directory : List.of("script/local", "script/ops")) {
            try (Stream<Path> paths = Files.walk(projectRoot().resolve(directory))) {
                paths.filter(Files::isRegularFile)
                        .filter(path -> path.toString().endsWith(".ps1"))
                        .filter(path -> !path.getFileName().toString().endsWith(".tests.ps1"))
                        .forEach(scripts::add);
            }
        }
        assertThat(scripts).isNotEmpty();
        for (Path script : scripts) {
            assertThat(lowerCase(Files.readString(script)))
                    .as("运维脚本不得调用已下线 Runtime: %s", script)
                    .doesNotContain(RETIRED_RUNTIME_MARKERS);
        }
    }

    private static String readProjectFile(String... segments) throws IOException {
        Path root = projectRoot();
        Path path = root;
        for (String segment : segments) path = path.resolve(segment);
        return Files.readString(path);
    }

    private static String lowerCase(String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    private static String normalizeLineEndings(String value) {
        return value.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static Path projectRoot() {
        Path current = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("pom.xml"))
                    && Files.isDirectory(current.resolve("foodmate-shared"))) return current;
            current = current.getParent();
        }
        throw new IllegalStateException("找不到 FoodMate 项目根目录");
    }
}
