# jvmos node agent image (release build). Context: the repository root (needs broker/broker.py).
#   docker build -f product/k8s/image/Dockerfile -t jvmos-nodeagent:0.2.1 .
# The agent is one Python file with no dependencies beyond the standard library.
# (k8s/build.sh builds the same image offline from local base images, for the test node.)
FROM python:3.12-slim
COPY broker/broker.py /app/broker.py
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
ENTRYPOINT ["python3", "-I", "/app/broker.py"]
