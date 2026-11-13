package com.foodmate.bootstrap.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/** 固化 Java-only Maven Reactor 模块集合和直接依赖方向。 */
class MavenModuleBoundaryTest {
    private static final Set<String> FORMAL_MODULES =
            Set.of(
                    "foodmate-shared",
                    "foodmate-application",
                    "foodmate-infra",
                    "foodmate-api",
                    "foodmate-bootstrap");

    private static final Set<String> RETIRED_MODULES =
            Set.of(
                    "foodmate-domain",
                    "foodmate-gateway-client",
                    "foodmate-model",
                    "foodmate-orchestrator",
                    "foodmate-rag",
                    "foodmate-sql-agent",
                    "foodmate-tool",
                    "foodmate-worker",
                    "agent-runtime",
                    "agent-stub");

    private static final Map<String, Set<String>> ALLOWED_MODULE_DEPENDENCIES =
            Map.of(
                    "foodmate-shared", Set.of(),
                    "foodmate-application", Set.of("foodmate-shared"),
                    "foodmate-infra", Set.of("foodmate-application", "foodmate-shared"),
                    "foodmate-api", Set.of("foodmate-application", "foodmate-shared"),
                    "foodmate-bootstrap",
                            Set.of(
                                    "foodmate-api",
                                    "foodmate-application",
                                    "foodmate-infra",
                                    "foodmate-shared"));

    @Test
    void rootReactorContainsOnlyFormalJavaModules() throws Exception {
        Document root = readXml(projectRoot().resolve("pom.xml"));
        assertThat(childTextValues(child(root.getDocumentElement(), "modules"), "module"))
                .containsExactlyInAnyOrderElementsOf(FORMAL_MODULES);
    }

    @Test
    void modulePomsFollowAllowedDependencyDirections() throws Exception {
        Path root = projectRoot();
        Map<String, Set<String>> actual = new HashMap<>();
        for (String module : FORMAL_MODULES) {
            actual.put(
                    module, moduleDependencies(readXml(root.resolve(module).resolve("pom.xml"))));
        }

        assertThat(actual).containsOnlyKeys(ALLOWED_MODULE_DEPENDENCIES.keySet());
        for (Map.Entry<String, Set<String>> entry : ALLOWED_MODULE_DEPENDENCIES.entrySet()) {
            assertThat(actual.get(entry.getKey()))
                    .as("模块 %s 的直接 Maven 依赖", entry.getKey())
                    .containsOnlyElementsOf(entry.getValue());
        }
    }

    @Test
    void retiredRuntimeModulesAreAbsentFromCurrentPoms() throws Exception {
        Path root = projectRoot();
        List<String> violations = new ArrayList<>();
        List<Path> poms = new ArrayList<>();
        poms.add(root.resolve("pom.xml"));
        poms.addAll(modulePoms(root));
        for (Path pom : poms) {
            String content = Files.readString(pom);
            for (String retired : RETIRED_MODULES) {
                if (content.contains("<module>" + retired + "</module>")
                        || content.contains("<artifactId>" + retired + "</artifactId>")) {
                    violations.add(pom + " contains retired module " + retired);
                }
            }
        }
        assertThat(violations).as("当前 Maven POM 不得重新引入已下线模块").isEmpty();
    }

    private static List<Path> modulePoms(Path root) throws IOException {
        List<Path> poms = new ArrayList<>();
        for (String module : FORMAL_MODULES) poms.add(root.resolve(module).resolve("pom.xml"));
        return poms;
    }

    private static Set<String> moduleDependencies(Document document) {
        Set<String> dependencies = new HashSet<>();
        Element dependenciesElement = child(document.getDocumentElement(), "dependencies");
        if (dependenciesElement == null) return dependencies;
        for (Element dependency : childElements(dependenciesElement, "dependency")) {
            String groupId = childText(dependency, "groupId");
            String artifactId = childText(dependency, "artifactId");
            if ("com.foodmate".equals(groupId)) dependencies.add(artifactId);
        }
        return dependencies;
    }

    private static List<String> childTextValues(Element parent, String name) {
        if (parent == null) return List.of();
        return childElements(parent, name).stream()
                .map(Element::getTextContent)
                .map(String::trim)
                .toList();
    }

    private static List<Element> childElements(Element parent, String name) {
        List<Element> elements = new ArrayList<>();
        NodeList nodes = parent.getChildNodes();
        for (int index = 0; index < nodes.getLength(); index++) {
            Node node = nodes.item(index);
            if (node instanceof Element element && name.equals(element.getTagName()))
                elements.add(element);
        }
        return elements;
    }

    private static Element child(Element parent, String name) {
        if (parent == null) return null;
        for (Element element : childElements(parent, name)) return element;
        return null;
    }

    private static String childText(Element parent, String name) {
        Element element = child(parent, name);
        return element == null ? "" : element.getTextContent().trim();
    }

    private static Document readXml(Path path) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(false);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        try (InputStream input = Files.newInputStream(path)) {
            return factory.newDocumentBuilder().parse(input);
        }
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
