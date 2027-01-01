FROM python:3.12-slim

ENV PYTHONUNBUFFERED=1

WORKDIR /app
COPY requirements.txt /app/requirements.txt
RUN pip install --no-cache-dir -r /app/requirements.txt

COPY db.py /app/db.py
COPY docker_mgr.py /app/docker_mgr.py
COPY app.py /app/app.py
COPY admin_cli.py /app/admin_cli.py
COPY static /app/static

EXPOSE 8080

CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "8080"]
