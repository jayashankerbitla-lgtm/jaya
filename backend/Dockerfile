FROM python:3.11-slim
WORKDIR /app
COPY . /app
EXPOSE 8080
CMD ["sh", "-c", "python3 server.py --host 0.0.0.0 --port ${PORT:-8080}"]
