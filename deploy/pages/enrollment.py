"""Private enrollment bridge. Keep lock descriptor 9 in host processes only."""
import asyncio
import json
import os
import socket
import struct
import sys
import tempfile
from pathlib import Path
from typing import Any, Protocol

LIMIT = 1_048_576
ENTRY = ["java", "-Dloader.main=co.datapipelines.application.pages.EnrollmentRequirementsMain",
         "-cp", "/app/datapipelines.jar", "org.springframework.boot.loader.launch.PropertiesLauncher"]
FAILURE = b'{"code":"page.unavailable"}\n'


def require(condition: bool) -> None:
    if not condition:
        raise ValueError("deployment refused")


class Deployment(Protocol):
    async def exchange(self, request: bytes, distribution: Path) -> bytes: ...


async def collect(stream: asyncio.StreamReader, limit: int) -> bytes:
    data = bytearray()
    while chunk := await stream.read(min(65536, limit + 1 - len(data))):
        data.extend(chunk)
        require(len(data) <= limit)
    return bytes(data)


async def start(argv: list[str], environment: dict[str, str], *,
                operator: bool = False) -> asyncio.subprocess.Process:
    return await asyncio.create_subprocess_exec(
        *argv, env=environment, pass_fds=(9,) if operator else (),
        stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE if operator else asyncio.subprocess.DEVNULL,
    )


async def finish(process: asyncio.subprocess.Process, data: bytes, limit: int) -> bytes:
    require(process.stdin is not None and process.stdout is not None)
    if data:
        process.stdin.write(data)
        await process.stdin.drain()
    process.stdin.close()
    output = await collect(process.stdout, limit)
    require(await process.wait() == 0)
    return output


async def stop(process: asyncio.subprocess.Process) -> None:
    if process.returncode is None:
        try:
            process.kill()
        except ProcessLookupError:
            pass
        await process.wait()


async def command(argv: list[str], environment: dict[str, str], data: bytes = b"",
                  limit: int = LIMIT) -> bytes:
    process = await start(argv, environment)
    try:
        return await finish(process, data, limit)
    finally:
        await stop(process)


async def check_fleet(distribution: Path, inventories: list[bytes]) -> None:
    require(1 <= len(inventories) <= 32)
    frame = bytearray(struct.pack(">I", len(inventories)))
    for inventory in inventories:
        require(0 < len(inventory) <= LIMIT)
        frame.extend(struct.pack(">I", len(inventory)))
        frame.extend(inventory)
    java = Path(os.environ["JAVA_HOME"]) / "bin/java"
    require(java.is_absolute() and java.is_file())
    argv = [str(java), "-cp", str(distribution / "lib/*"),
            "co.datapipelines.pages.store.FleetAdmissionMain"]
    env = {name: os.environ[name] for name in (
        "DP_PAGES_FLEET_CAPABILITIES_FILE", "DP_PAGES_FLEET_CAPABILITIES_SHA256")}
    require(await command(argv, env, bytes(frame), 0) == b"")


def coordinates(profile: dict[str, Any]) -> str:
    metadata = profile["metadata_target"]
    ref = metadata["reader_credential_ref"]
    require(ref != metadata["credential_ref"])
    return json.dumps({key: metadata[key] for key in
                       ("host", "port", "database", "schema", "reader_credential_ref")})


async def relay(listener: socket.socket, deployment: Deployment, distribution: Path) -> None:
    loop = asyncio.get_running_loop()
    client, _ = await loop.sock_accept(listener)
    with client:
        async with asyncio.timeout(29):
            request = bytearray()
            while chunk := await loop.sock_recv(client, 1025):
                request.extend(chunk)
                require(len(request) <= 1024)
            require(request.endswith(b"\n") and request.count(b"\n") == 1)
            response = await deployment.exchange(bytes(request), distribution)
            require(0 < len(response) <= LIMIT + 66)
            await loop.sock_sendall(client, response)


async def dispatch(listener: socket.socket, distribution: Path, deployment: Deployment,
                   args: list[str]) -> int:
    permitted = (
        "HOME", "JAVA_HOME", "APP_COMPOSE_PROJECT", "DP_PAGES_CUSTODY_INHERITED",
        "DP_PAGES_CUSTODY_LOCK_FILE", "DP_PAGES_STORE_PROFILE",
        "DP_PAGES_FLEET_CAPABILITIES_FILE", "DP_PAGES_FLEET_CAPABILITIES_SHA256",
    )
    environment = {key: os.environ[key] for key in permitted if key in os.environ}
    environment.update(PATH="/usr/bin:/bin", DP_PAGES_ENROLLMENT_SOCKET=str(listener.getsockname()))
    argv = [str(distribution / "bin/dp-pages-store"), "enroll", *args]
    operator = await start(argv, environment, operator=True)
    try:
        require(operator.stdin is not None and operator.stdout is not None and operator.stderr is not None)
        operator.stdin.close()
        async with asyncio.TaskGroup() as tasks:
            bridge = tasks.create_task(relay(listener, deployment, distribution))
            output = tasks.create_task(collect(operator.stdout, 4096))
            diagnostic = tasks.create_task(collect(operator.stderr, 4096))
            status = await operator.wait()
            # An exact repeat or an already committed intent needs no reader.
            if not bridge.done():
                bridge.cancel()
        require(status in (0, 1, 2))
        require(bool(output.result()) == (status == 0))
        require(bool(diagnostic.result()) == (status != 0))
        if status == 1:
            diagnostic_fields = json.loads(diagnostic.result())
            require(set(diagnostic_fields) <= {"code", "installation_id"})
            require(diagnostic_fields["code"] in ("page.recovery_hold", "page.unavailable",
                                                  "page.conflict", "page.incompatible"))
        if status == 2:
            require(diagnostic.result() == b"Usage: dp-pages-store <command> <options>\n")
        sys.stdout.buffer.write(output.result())
        sys.stderr.buffer.write(diagnostic.result())
        return status
    finally:
        await stop(operator)


async def main(args: list[str]) -> int:
    from serving import serving

    distribution = Path(os.environ["PAGES_STORE_HOME"])
    require(distribution.is_absolute() and distribution.resolve(strict=True) == distribution)
    if os.environ["PAGES_DEPLOYMENT"] == "helm":
        require(os.environ["DP_PAGES_CUSTODY_LOCK_FILE"] == os.environ["PAGES_RELEASE_LOCK"])
    deployment = serving()
    with tempfile.TemporaryDirectory(dir="/tmp", prefix="pages-") as folder:
        with socket.socket(socket.AF_UNIX) as listener:
            listener.bind(str(Path(folder) / "enroll.sock"))
            listener.listen(1)
            listener.setblocking(False)
            async with asyncio.timeout(90):
                return await dispatch(listener, distribution, deployment, args)


def launch() -> None:
    try:
        sys.exit(asyncio.run(main(sys.argv[1:])))
    except (Exception, KeyboardInterrupt):
        sys.stderr.buffer.write(FAILURE)
        sys.exit(1)
