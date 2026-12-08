FROM python:3.12-slim
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
WORKDIR /srv
COPY requirements.txt .
# Lock con hashes (--require-hashes) y solo wheels precompiladas (--only-binary): no se
# ejecutan scripts de instalacion de terceros y no cambian las versiones resueltas.
RUN pip install --no-cache-dir --require-hashes --only-binary :all: -r requirements.txt
COPY app ./app
# Usuario sin privilegios
RUN useradd --no-create-home --uid 10001 app
USER app
EXPOSE 8000
# MODO=api    -> API REST FastAPI (uvicorn)
# MODO=worker -> consumidor RabbitMQ de la cola pagos.solicitudes
CMD ["sh", "-c", "if [ \"$MODO\" = \"worker\" ]; then python -m app.worker; else uvicorn app.main:app --host 0.0.0.0 --port 8000; fi"]
