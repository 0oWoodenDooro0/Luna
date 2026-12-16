# syntax=docker/dockerfile:1

# Stage 1: Build stage
FROM eclipse-temurin:17-jdk-jammy AS builder
WORKDIR /app

# Copy gradle wrapper and build files first to leverage Docker layer caching
COPY gradlew gradlew.bat settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle ./gradle
COPY libs/socialpeek/build.gradle.kts ./libs/socialpeek/
COPY libs/gemini/build.gradle.kts ./libs/gemini/
COPY libs/config/build.gradle.kts ./libs/config/
COPY libs/sqlite/build.gradle.kts ./libs/sqlite/
COPY libs/mcp-data/build.gradle.kts ./libs/mcp-data/
COPY libs/ledger/build.gradle.kts ./libs/ledger/
COPY libs/portfolio/build.gradle.kts ./libs/portfolio/
COPY libs/gmail/build.gradle.kts ./libs/gmail/
COPY mcp-server/build.gradle.kts ./mcp-server/
COPY assistant/build.gradle.kts ./assistant/

# Make gradlew executable and download the Gradle distribution, retrying transient
# CDN failures (timeouts / HTTP 504) so a single flaky download doesn't fail the build
RUN chmod +x gradlew gradle/gradle-retry.sh && \
    for attempt in 1 2 3 4 5; do \
        ./gradlew --version --no-daemon && break; \
        [ "$attempt" -eq 5 ] && exit 1; \
        echo "Gradle distribution download failed (attempt $attempt), retrying..."; \
        sleep $((attempt * 5)); \
    done

# Fetch dependencies (retrying transient Maven Central / Plugin Portal 429 & 5xx failures)
RUN ./gradle/gradle-retry.sh ./gradlew dependencies --no-daemon || true

# Copy source code
COPY src ./src
COPY libs ./libs
COPY mcp-server ./mcp-server
COPY assistant ./assistant
COPY .env.example ./.env.example

# Build the fat jar, mcp-server, and assistant distributions (retrying transient 429 & 5xx failures)
RUN ./gradle/gradle-retry.sh ./gradlew jar :mcp-server:installDist :assistant:installDist --no-daemon

# Stage 2: Runtime stage
FROM eclipse-temurin:17-jre-jammy
ARG TARGETARCH
ARG SQLITE_VEC_VERSION=0.1.9
WORKDIR /app

# Create non-root user and data directories
RUN useradd -m -u 1000 luna && \
    mkdir -p /app/data /app/.data /app/lib && \
    chown -R luna:luna /app

# Install architecture-matched sqlite-vec loadable extension with checksum verification
RUN set -eux; \
    case "${TARGETARCH:-amd64}" in \
        amd64) ARCH="x86_64"; SHA256="b959baa1d8dc88861b1edb337b8587178cdcb12d60b4998f9d10b6a82052d5d7" ;; \
        arm64) ARCH="aarch64"; SHA256="ea03d39541e478fab5974253c461e1cb5d77742f69e40cf96e3fad5bc309a37c" ;; \
        *) echo "Unsupported TARGETARCH: ${TARGETARCH}" >&2; exit 1 ;; \
    esac; \
    curl -fsSL "https://github.com/asg017/sqlite-vec/releases/download/v${SQLITE_VEC_VERSION}/sqlite-vec-${SQLITE_VEC_VERSION}-loadable-linux-${ARCH}.tar.gz" -o /tmp/sqlite-vec.tar.gz; \
    echo "${SHA256}  /tmp/sqlite-vec.tar.gz" | sha256sum -c -; \
    tar -xzf /tmp/sqlite-vec.tar.gz -C /app/lib vec0.so; \
    rm -f /tmp/sqlite-vec.tar.gz; \
    chown -R luna:luna /app/lib && chmod 0755 /app/lib && chmod 0644 /app/lib/vec0.so

# Copy fat jar, mcp-server, and assistant from builder stage
COPY --from=builder --chown=luna:luna /app/build/libs/Luna-*.jar /app/Luna.jar
COPY --from=builder --chown=luna:luna /app/mcp-server/build/install/mcp-server /app/mcp-server
COPY --from=builder --chown=luna:luna /app/assistant/build/install/assistant /app/assistant
COPY --chown=luna:luna .env.example /app/.env.example
COPY --chown=luna:luna scripts/ /app/scripts/

RUN chmod +x /app/scripts/*.sh

ENV JAVA_TOOL_OPTIONS="-Xmx384m -XX:+UseSerialGC"
ENV SQLITE_VEC_EXTENSION_PATH="/app/lib/vec0.so"

USER luna

# Expose default HTTP ports (Luna: 8080, MCP Server: 8081, Personal Assistant: 8082)
EXPOSE 8080 8081 8082

# Expose volume for persistent SQLite database and logs
VOLUME ["/app/.data", "/app/data"]

ENTRYPOINT ["java", "-jar", "/app/Luna.jar"]
