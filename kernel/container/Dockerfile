# The image that applications are built on: `java` in it starts a jvmos machine instead of a JVM process. From the repository root:
#   docker build -t jvmos-runtime -f kernel/container/Dockerfile .
# and then, for the application, what one would write with any Java image:
#   FROM jvmos-runtime
#   COPY app.jar /app/app.jar
#   CMD ["java", "-jar", "/app/app.jar"]
#   docker run --device /dev/kvm -p 8080:8080 IMAGE
FROM golang:1.25 AS launcher
COPY kernel/container/launcher /src
RUN cd /src && CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /launcher .

FROM eclipse-temurin:25-jdk-noble AS bundle
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
      build-essential console-setup-linux e2fsprogs python3 qemu-system-x86 && rm -rf /var/lib/apt/lists/*
COPY env.sh /src/
COPY kernel /src/kernel
RUN /src/kernel/container/bundle.sh /opt/jvmos
COPY --from=launcher /launcher /opt/jvmos/launcher
RUN ln -s launcher /opt/jvmos/jvmos-runc && cp /src/kernel/container/install.sh /opt/jvmos/

FROM ubuntu:24.04
COPY --from=bundle /opt/jvmos /opt/jvmos
RUN ln -s /opt/jvmos/launcher /usr/local/bin/java && ln -s /opt/jvmos/launcher /usr/local/bin/jvmos
