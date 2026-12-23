# The speech model is not part of the image. It is downloaded into the data folder at the first start.
FROM python:3.13.18-slim-trixie@sha256:608ead88b4be5e5f73e861b3fc7cc07076c9565a907051140a252e4d7be36534
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 HOME=/tmp \
    HF_HOME=/data/models/.cache HF_HUB_DISABLE_TELEMETRY=1 HF_HUB_DISABLE_XET=1 HF_HUB_DISABLE_PROGRESS_BARS=1
COPY requirements.txt /app/requirements.txt
RUN pip install --no-cache-dir --only-binary=:all: --root-user-action=ignore -r /app/requirements.txt
COPY transcriber.py /app/transcriber.py
RUN chmod -R a+rX /app && mkdir -p /data /library/main /library/second
WORKDIR /app
USER 1000:1000
HEALTHCHECK --interval=60s --timeout=20s --retries=3 --start-period=60s CMD ["python", "/app/transcriber.py", "health"]
ENTRYPOINT ["python", "/app/transcriber.py"]
