FROM python:3.13-slim
WORKDIR /app
COPY darkforest/__init__.py ./darkforest/
COPY darkforest/events ./darkforest/events/
COPY darkforest/web ./darkforest/web/
COPY deploy/container.py ./container.py
RUN mkdir -p /data && chown 65532:65532 /data && chmod 700 /data
ENV DARKFOREST_STATE_DIR=/data DARKFOREST_HOST=0.0.0.0 PYTHONDONTWRITEBYTECODE=1
USER 65532:65532
EXPOSE 8765
ENTRYPOINT ["python", "container.py"]
