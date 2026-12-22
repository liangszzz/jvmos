# arbiter node agent image (release build). Context: memory-arbiter/.
#   docker build -f k8s/image/Dockerfile -t arbiter-nodeagent:0.2.1 .
# The agent is one Python file with no dependencies beyond the standard library.
# (k8s/build.sh builds the same image offline from local base images, for the test node.)
FROM python:3.12-slim
COPY node-agent/arbiter.py /app/arbiter.py
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
ENTRYPOINT ["python3", "-I", "/app/arbiter.py"]
