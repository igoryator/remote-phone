FROM debian:bookworm-slim

ENV DEBIAN_FRONTEND=noninteractive
ENV PYTHONUNBUFFERED=1

RUN apt-get update -qq && apt-get install -y --no-install-recommends \
    python3 adb ca-certificates procps \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app
COPY server.py /app/server.py
COPY remote-phone-agent.jar /app/remote-phone-agent.jar

EXPOSE 9000

CMD ["python3", "/app/server.py"]
