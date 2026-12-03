FROM python:3.14-slim
WORKDIR /runtime
COPY workflows/n8n/runtime/requirements.txt ./
RUN pip install --no-cache-dir -r requirements.txt
COPY workflows/n8n/runtime/ ./
COPY contracts/commands/studies/v1/NotifyStudyRegistered.schema.json ./command.schema.json
USER 65534:65534
EXPOSE 8090
CMD ["python", "runtime.py"]
