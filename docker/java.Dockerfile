FROM maven:3.9.11-eclipse-temurin-21 AS build

WORKDIR /workspace
COPY . .
# Windows 工作区可能以 CRLF 检出，先在 Linux 构建阶段统一 Java 源文件换行。
RUN find . -type f -name '*.java' -exec sed -i 's/\r$//' {} +
RUN for attempt in 1 2 3; do \
      mvn -B -pl foodmate-bootstrap -am -DskipTests -Palibaba-code-style verify && exit 0; \
      echo "Maven build attempt $attempt failed; retrying..." >&2; \
      sleep 5; \
    done; \
    exit 1

FROM eclipse-temurin:21-jre

WORKDIR /app
COPY --from=build /workspace/foodmate-bootstrap/target/foodmate-bootstrap-0.1.0-SNAPSHOT.jar /app/foodmate.jar

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/foodmate.jar"]
