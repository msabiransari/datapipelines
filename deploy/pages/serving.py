"""Resolve the fenced serving set independently of the mounted inventory."""
import asyncio
import json
import os
import re
import secrets
from pathlib import Path
from typing import Any

from enrollment import ENTRY, LIMIT, Deployment, check_fleet, command, coordinates, finish, require, start, stop

MOUNT = "/run/secrets/dp-pages/metadata-reader"
DIGEST = re.compile(r"sha256:[0-9a-f]{64}")
DOCKER = ["/usr/bin/docker", "--host", "unix:///var/run/docker.sock"]


def document(path: str) -> dict[str, Any]:
    file = Path(path)
    require(file.is_absolute() and file.resolve(strict=True) == file and file.is_file())
    with file.open("rb") as stream:
        raw = stream.read(LIMIT + 1)
    require(len(raw) <= LIMIT)
    return json.loads(raw.decode("utf-8"))


def reader_environment() -> dict[str, str]:
    profile = document(os.environ["DP_PAGES_STORE_PROFILE"])
    return {
        "DP_PAGES_ENROLLMENT_COORDINATES": coordinates(profile),
        "DP_PAGES_ENROLLMENT_READER_USER": os.environ["DP_PAGES_ENROLLMENT_READER_USER"],
        "DP_PAGES_INSTALLATION_ID": profile["installation_id"],
    }


def images() -> list[str]:
    fleet = json.loads(os.environ["PAGES_SERVING_IMAGES"])
    require(isinstance(fleet, list) and 1 <= len(fleet) <= 32)
    require(all(isinstance(item, str) and 0 < len(item) <= 512 for item in fleet))
    require(len(set(fleet)) == len(fleet))
    return fleet


class Compose:
    def __init__(self) -> None:
        project = os.environ.get("APP_COMPOSE_PROJECT", "dp")
        require(re.fullmatch("[a-z0-9][a-z0-9_-]*", project) is not None)
        self.project = project
        self.compose = [*DOCKER, "compose", "-p", project, "--profile", "pages-enrollment", "-f", "deploy/compose.yml",
                        "-f", "deploy/compose.local-build.yml", "--env-file", "deploy/env/defaults.env"]
        if Path("deploy/secrets.env").exists():
            self.compose.extend(["--env-file", "deploy/secrets.env"])
        self.system = {"PATH": "/usr/bin:/bin", "HOME": os.environ["HOME"]}

    async def inspect(self, name: str) -> dict[str, Any]:
        raw = await command([*DOCKER, "container", "inspect", name], self.system)
        result, = json.loads(raw)
        return result

    async def inventory(self, image: str) -> bytes:
        require(DIGEST.fullmatch(image) is not None)
        argv = [*DOCKER, "run", "--rm", "--network", "none", "--read-only",
                "--pull", "never", "--log-driver", "none", "--cap-drop", "ALL",
                "--entrypoint", ENTRY[0], image, *ENTRY[1:], "--inventory"]
        return await command(argv, self.system)

    async def verify(self, name: str, image: str, parameters: dict[str, str], source: str) -> None:
        while True:
            listing = await command([*DOCKER, "ps", "-q", "--no-trunc",
                                     "--filter", f"name=^/{name}$"], self.system)
            if listing:
                break
            await asyncio.sleep(0.1)
        running = await self.inspect(listing.decode("ascii").strip())
        require(running["Name"] == "/" + name and running["Image"] == image)
        require(running["State"]["Running"] and running["Config"]["Entrypoint"] == ENTRY)
        require(running["Config"]["Labels"]["com.docker.compose.project"] == self.project)
        require(running["Config"]["Labels"]["com.docker.compose.service"] == "pages-enrollment-reader")
        require(running["HostConfig"]["LogConfig"]["Type"] == "none")
        require(not running["HostConfig"]["PortBindings"] and not running["HostConfig"]["Privileged"])
        mount, = running["Mounts"]
        require(mount["Type"] == "bind" and mount["Source"] == source)
        require(mount["Destination"] == MOUNT and mount["RW"] is False)
        for key, value in parameters.items():
            require([item for item in running["Config"]["Env"] if item.startswith(key + "=")] == [key + "=" + value])

    async def exchange(self, request: bytes, distribution: Path) -> bytes:
        parameters = reader_environment()
        directory = Path(os.environ["DP_PAGES_ENROLLMENT_READER_MOUNT"])
        require(directory.is_absolute() and directory.resolve(strict=True) == directory)
        require(directory.stat().st_mode & 0o022 == 0)
        reference = json.loads(parameters["DP_PAGES_ENROLLMENT_COORDINATES"])["reader_credential_ref"]
        require(re.fullmatch("[a-zA-Z0-9_-]+", reference) is not None)
        credential, = directory.iterdir()
        require(credential.name == reference and credential.is_file() and not credential.is_symlink())
        require(credential.stat().st_nlink == 1 and credential.stat().st_mode & 0o027 == 0)
        env = dict(self.system, **parameters, DP_PAGES_ENROLLMENT_READER_MOUNT=str(directory))
        env["IMAGE_TAG"] = os.environ.get("IMAGE_TAG") or (
            "datapipelines:local" if self.project == "dp" else "datapipelines:local-" + self.project)
        model = json.loads(await command([*self.compose, "config", "--format", "json"], env))
        services = model["services"]
        serving_image = services["datapipelines"]["image"]
        require(services["pages-enrollment-reader"]["image"] == serving_image == env["IMAGE_TAG"])
        resolved = await command([*DOCKER, "image", "inspect", "--format", "{{.Id}}", serving_image], self.system)
        fleet = images()
        require(resolved.decode("ascii").strip() == fleet[0])
        await check_fleet(distribution, [await self.inventory(image) for image in fleet])
        name = "pages-reader-" + secrets.token_hex(12)
        argv = [*self.compose, "run", "--rm", "--no-deps", "-T", "--name", name,
                "--pull", "never", "pages-enrollment-reader"]
        process = await start(argv, env)
        try:
            async with asyncio.TaskGroup() as tasks:
                verified = tasks.create_task(self.verify(name, fleet[0], parameters, str(directory)))
                exited = tasks.create_task(process.wait())
                await asyncio.wait([verified, exited], return_when=asyncio.FIRST_COMPLETED)
                require(verified.done() and not exited.done())
                exited.cancel()
            require(process.returncode is None)
            return await finish(process, request, LIMIT + 66)
        finally:
            await stop(process)
            async with asyncio.timeout(5):
                remaining = await command([*DOCKER, "ps", "-aq", "--no-trunc",
                                           "--filter", f"name=^/{name}$"], self.system)
                if remaining:
                    owner = await self.inspect(remaining.decode("ascii").strip())
                    require(owner["Config"]["Labels"]["com.docker.compose.project"] == self.project)
                    require(owner["Config"]["Labels"]["com.docker.compose.service"] == "pages-enrollment-reader")
                    await command([*DOCKER, "rm", "-f", owner["Id"]], self.system)


def serving() -> Deployment:
    if os.environ["PAGES_DEPLOYMENT"] == "compose":
        return Compose()
    require(os.environ["PAGES_DEPLOYMENT"] == "helm")
    from cluster import Helm

    return Helm()
