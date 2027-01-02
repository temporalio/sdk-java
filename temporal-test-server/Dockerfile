FROM gcr.io/distroless/base
COPY temporal-test-server ./
EXPOSE 7233
# Listen on all interfaces so the published port is reachable from outside the container.
ENTRYPOINT ["./temporal-test-server", "7233", "--ip", "0.0.0.0"]
