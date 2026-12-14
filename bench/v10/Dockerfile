# V10: the E8 service as a container (local base image, no download)
FROM eclipse-temurin:25-jre-alpine
COPY sbapp.jar jvmos-agent.jar /app/
ENV JAVA_OPTS=""
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -Xshare:auto -Xlog:disable -Xlog:all=warning:stderr -jar /app/sbapp.jar"]
