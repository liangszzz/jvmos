# The example service with the arbiter starter (no -javaagent). Context: examples/sbapp-starter/target/image, made by
# memory-arbiter/k8s/e2e.sh: app.jar + lib/*.jar (the starter and arbiter-agent included).
FROM eclipse-temurin:25-jre-alpine
COPY lib/ /app/lib/
COPY app.jar /app/
ENV JAVA_OPTS=""
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -cp '/app/app.jar:/app/lib/*' io.arbiter.arbiter.examples.sbapp.SbApp"]
