"""Execute only in an isolated Pod from the fenced release's reader render."""
import asyncio
import copy
import json
import os
import re
import secrets
from pathlib import Path
from typing import Any

import yaml

from enrollment import ENTRY, LIMIT, check_fleet, command, require
from serving import DIGEST, MOUNT, images, reader_environment


def rendered(variable: str, kind: str) -> dict[str, Any]:
    file = Path(os.environ[variable])
    require(file.is_absolute() and file.resolve(strict=True) == file)
    with file.open("rb") as stream:
        raw = stream.read(LIMIT + 1)
    require(len(raw) <= LIMIT)
    document = yaml.safe_load(raw)
    require(document["kind"] == kind)
    return document


def pinned(reference: str) -> str:
    """The configured serving reference must name one immutable build: repository[:tag]@sha256:<digest>."""
    name, separator, digest = reference.partition("@")
    require(separator == "@" and DIGEST.fullmatch(digest) is not None)
    directory, slash, last = name.rpartition("/")
    repository = directory + slash + last.partition(":")[0]
    require(re.fullmatch(r"[a-z0-9][a-z0-9.:/_-]*", repository) is not None and not repository.endswith(("/", ":")))
    return repository + "@" + digest


def validate_isolation(spec: dict[str, Any]) -> None:
    require(spec["automountServiceAccountToken"] is False)
    require(not spec.get("initContainers") and not spec.get("ephemeralContainers"))
    require(not any(spec.get(flag) for flag in ("hostNetwork", "hostPID", "hostIPC", "shareProcessNamespace")))
    require(spec["restartPolicy"] == "Never" and 0 < spec["activeDeadlineSeconds"] <= 120)
    reader, = spec["containers"]
    require(reader["name"] == "reader" and reader["command"] == ["sleep", "110"])
    require(not reader.get("args") and not reader.get("ports") and not reader.get("envFrom"))
    require(not any(reader.get(probe) for probe in ("startupProbe", "livenessProbe", "readinessProbe")))
    require(not reader.get("lifecycle") and not reader["securityContext"].get("privileged"))
    require(reader["securityContext"]["readOnlyRootFilesystem"] is True)
    require(reader["securityContext"]["allowPrivilegeEscalation"] is False)
    require(not spec.get("hostAliases") and not reader.get("workingDir"))


def validate_mount(spec: dict[str, Any], reference: str) -> None:
    validate_isolation(spec)
    reader, = spec["containers"]
    mount, = reader["volumeMounts"]
    require(mount == {"name": "metadata-reader", "mountPath": MOUNT, "readOnly": True})
    volume, = spec["volumes"]
    require(volume["name"] == "metadata-reader")
    secret = volume["secret"]
    require(secret["secretName"] == os.environ["PAGES_READER_SECRET"])
    require(secret["items"] == [{"key": reference, "path": reference}])


def validate_environment(spec: dict[str, Any], expected: dict[str, str]) -> None:
    actual = spec["containers"][0]["env"]
    require(len(actual) == len(expected) and all(set(field) == {"name", "value"} for field in actual))
    values = {entry["name"]: entry["value"] for entry in actual}
    field = "DP_PAGES_ENROLLMENT_COORDINATES"
    require(json.loads(values.pop(field)) == json.loads(expected[field]))
    require(values == {key: value for key, value in expected.items() if key != field})


class Helm:
    def __init__(self) -> None:
        self.namespace = os.environ["PAGES_NAMESPACE"]
        require(re.fullmatch("[a-z0-9][a-z0-9-]{0,62}", self.namespace) is not None)
        context = os.environ["PAGES_CONTEXT"]
        require(context and not context.startswith("-"))
        require("DP_PAGES_CUSTODY_LOCK_FILE" in os.environ)
        binary = Path(os.environ["PAGES_KUBECTL"])
        require(binary.is_absolute() and binary.resolve(strict=True) == binary)
        self.kube = [str(binary), "--context", context, "-n", self.namespace]
        self.env = {"KUBECONFIG": os.environ["KUBECONFIG"], "HOME": os.environ["HOME"], "PATH": "/usr/bin:/bin"}
        self.reader = rendered("PAGES_RENDERED_READER", "Pod")
        service = rendered("PAGES_RENDERED_DEPLOYMENT", "Deployment")
        self.serving = service["spec"]["template"]["spec"]["containers"][0]["image"]
        require(self.reader["spec"]["containers"][0]["image"] == self.serving)
        for resource in (self.reader, service):
            require(resource["metadata"].get("namespace", self.namespace) == self.namespace)

    async def resource(self, *arguments: str, data: bytes = b"") -> dict[str, Any]:
        return json.loads(await command([*self.kube, *arguments, "-o", "json"], self.env, data))

    async def observe(self, name: str, uid: str, image: str, reference: str | None) -> None:
        while True:
            pod = await self.resource("get", "pod", name)
            require(pod["metadata"]["uid"] == uid and not pod["metadata"].get("deletionTimestamp"))
            require(pod["metadata"]["namespace"] == self.namespace)
            require(pod["spec"]["containers"][0]["image"] == image)
            require(pod["status"]["phase"] in ("Pending", "Running"))
            if pod["status"]["phase"] == "Running":
                break
            await asyncio.sleep(0.25)
        spec = pod["spec"]
        if reference is None:
            validate_isolation(spec)
            require(not spec.get("volumes") and not spec["containers"][0].get("volumeMounts"))
            require(not spec["containers"][0].get("env"))
        else:
            validate_mount(spec, reference)
            validate_environment(spec, reader_environment())
        status, = pod["status"]["containerStatuses"]
        require(status["name"] == "reader" and status["ready"])
        require(status["restartCount"] == 0 and "running" in status["state"])
        require(status["imageID"].removeprefix("docker-pullable://") == image)

    async def isolated(self, name: str) -> None:
        labels = self.reader["metadata"]["labels"]
        resources = await self.resource("get", "services")
        for service in resources["items"]:
            selector = service["spec"].get("selector")
            if selector:
                require(not selector.items() <= labels.items())
        require(self.reader["metadata"]["name"] == name)

    async def exchange(self, request: bytes, distribution: Path) -> bytes:
        require((await self.resource("get", "namespace", self.namespace))["metadata"]["uid"] == os.environ["PAGES_NAMESPACE_UID"])
        spec = self.reader["spec"]
        parameters = reader_environment()
        reference = json.loads(parameters["DP_PAGES_ENROLLMENT_COORDINATES"])["reader_credential_ref"]
        validate_mount(spec, reference)
        validate_environment(spec, parameters)
        fleet = images()
        require(all(DIGEST.fullmatch(image.rpartition("@")[2]) for image in fleet))
        # A tag can resolve to another build after enrollment; only a digest-pinned reference names this one.
        require(fleet[0] == pinned(self.serving))
        require(all(re.fullmatch(r"[a-z0-9][a-z0-9.:/_-]*@sha256:[a-f0-9]{64}", image) for image in fleet))
        inventories: list[bytes] = []
        for image in reversed(fleet):
            async with asyncio.timeout(22):
                inventories.append(await self.evaluate(image, reference, request if image == fleet[0] else None,
                                                       inventories, distribution))
        return inventories[-1]

    async def evaluate(self, image: str, reference: str, request: bytes | None,
                       inventories: list[bytes], distribution: Path) -> bytes:
        name = "pages-reader-" + secrets.token_hex(12)
        owner = secrets.token_hex(16)
        self.reader["metadata"]["name"] = name
        self.reader["metadata"]["labels"]["pages-attempt"] = owner
        pod = copy.deepcopy(self.reader)
        spec = pod["spec"]
        reader, = spec["containers"]
        reader["image"] = image
        if request is None:
            # Additional serving builds contribute inventories without metadata authority.
            del spec["volumes"], reader["volumeMounts"], reader["env"]
        await self.isolated(name)
        uid = None
        try:
            created = await self.resource("create", "-f", "-", data=json.dumps(pod).encode())
            uid = created["metadata"]["uid"]
            await self.observe(name, uid, image, reference if request is not None else None)
            execute = [*self.kube, "exec", "-i", name, "--", *ENTRY]
            inventory = await command([*execute, "--inventory"], self.env)
            if request is None:
                return inventory
            await check_fleet(distribution, [inventory, *inventories])
            await self.observe(name, uid, image, reference)
            return await command(execute, self.env, request, LIMIT + 66)
        finally:
            async with asyncio.timeout(7):
                current = await self.resource("get", "pod", name, "--ignore-not-found")
                require(current["metadata"]["labels"]["pages-attempt"] == owner)
                require(uid is None or current["metadata"]["uid"] == uid)
                await command([*self.kube, "delete", "pod", name, "--wait=true", "--timeout=5s"], self.env)
