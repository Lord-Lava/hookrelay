"""The operator's end of the SSH tunnel of docs/runbooks/keycloak-operations.md, for
scripts/test_game_day_browser.py: forwards 127.0.0.1:8081 to Keycloak's listener 127.0.0.1:8080 inside
Keycloak's own network namespace. Python standard library."""
import socket
import threading


def pump(source, target):
    try:
        while data := source.recv(65536):
            target.sendall(data)
    except OSError:
        pass
    try:
        target.shutdown(socket.SHUT_WR)
    except OSError:
        pass


def main():
    server = socket.create_server(('127.0.0.1', 8081))
    while True:
        client, _ = server.accept()
        try:
            upstream = socket.create_connection(('127.0.0.1', 8080))
        except OSError:  # Keycloak is still starting
            client.close()
            continue
        for pair in ((client, upstream), (upstream, client)):
            threading.Thread(target=pump, args=pair, daemon=True).start()


if __name__ == '__main__':
    main()
