# The server needs nothing but Python itself, there are no packages to install.
FROM python:3.13.18-slim-trixie@sha256:608ead88b4be5e5f73e861b3fc7cc07076c9565a907051140a252e4d7be36534
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 PYTHONPATH=/app
COPY lorecue /app/lorecue
RUN chmod -R a+rX /app \
 && printf '#!/bin/sh\nexec python -m lorecue "$@"\n' > /usr/local/bin/lorecue \
 && chmod 755 /usr/local/bin/lorecue \
 && mkdir -p /data /keys /library/main /library/second
WORKDIR /app
USER 1000:1000
EXPOSE 8674
HEALTHCHECK --interval=30s --timeout=10s --retries=3 --start-period=20s CMD ["lorecue", "health"]
ENTRYPOINT ["lorecue"]
CMD ["serve"]
