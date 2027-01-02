FROM debian:bookworm-slim

ENV DEBIAN_FRONTEND=noninteractive
ENV PYTHONUNBUFFERED=1

RUN apt-get update -qq && apt-get install -y --no-install-recommends \
    python3 python3-websockets adb ca-certificates procps \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app
COPY gateway.py /app/gateway.py
COPY v4l2_writer.py /app/v4l2_writer.py
COPY placeholder_720p.jpg /app/placeholder_720p.jpg
COPY remote-phone-agent.jar /app/remote-phone-agent.jar
COPY remote-x264-enc /app/remote-x264-enc

EXPOSE 9443
EXPOSE 9444

CMD ["python3", "/app/gateway.py"]
