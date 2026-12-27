"""Offline custody, image and bridge controls. No deployment access required."""
import asyncio
import hashlib
import json
import os
import socket
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from cluster import pinned, validate_environment, validate_mount
from enrollment import ENTRY, FAILURE, LIMIT, check_fleet, command, relay
from serving import MOUNT, Compose, coordinates

DIST = Path("modules/pages-store/build/install/dp-pages-store").resolve()
FIRST = b'{"catalogIds":["list@1","text@1"],"schemas":{"page":[1,3]},"writers":{"page":[3,5]}}'
SECOND = b'{"catalogIds":["text@1"],"schemas":{"page":[2,5]},"writers":{"page":[1,4]}}'
COMMON = b'{"catalogIds":["text@1"],"schemas":{"page":[2,3]},"writers":{"page":[3,4]}}'


class Echo:
    async def exchange(self, request: bytes, distribution: Path) -> bytes:
        return request + b"reply"


class ReaderTest(unittest.IsolatedAsyncioTestCase):
    async def test_private_channel(self) -> None:
        with tempfile.TemporaryDirectory() as directory, socket.socket(socket.AF_UNIX) as listener:
            address = directory + "/enroll.sock"
            listener.bind(address)
            listener.listen(1)
            listener.setblocking(False)
            for request in (b"{}\n", b"{}\n{}\n", b"x" * 1024 + b"\n"):
                reader, writer = await asyncio.open_unix_connection(address)
                writer.write(request)
                writer.write_eof()
                if request == b"{}\n":
                    await relay(listener, Echo(), DIST)
                    self.assertEqual(await reader.read(), request + b"reply")
                else:
                    with self.assertRaises(ValueError):
                        await relay(listener, Echo(), DIST)
                    self.assertEqual(await reader.read(), b"")
                writer.close()
                await writer.wait_closed()

    async def test_child_failure_and_bounds(self) -> None:
        for code in ("import sys;sys.stdout.write('ok');sys.exit(1)", "print('abcd')"):
            with self.assertRaises(ValueError):
                await command(["/usr/bin/python3", "-c", code], {}, limit=3)
        with self.assertRaises(TimeoutError):
            async with asyncio.timeout(0.2):
                await command(["/usr/bin/sleep", "10"], {})

    async def test_packaged_inventory(self) -> None:
        server = Path("modules/app/build/libs/datapipelines-app.jar")
        resource = await command([*ENTRY[:3], str(server), ENTRY[4], "--inventory"],
                                 {"PATH": os.environ["JAVA_HOME"] + "/bin:/usr/bin"})
        self.assertGreater(len(json.loads(resource)["catalogIds"]), 0)
        with tempfile.TemporaryDirectory() as directory:
            file = Path(directory) / "proposed"
            file.write_bytes(resource)
            settings = {"DP_PAGES_FLEET_CAPABILITIES_FILE": str(file),
                        "DP_PAGES_FLEET_CAPABILITIES_SHA256": hashlib.sha256(resource).hexdigest()}
            with patch.dict(os.environ, settings):
                await check_fleet(DIST, [resource])
                with self.assertRaises(ValueError):
                    await check_fleet(DIST, [resource, COMMON])

    async def test_exact_fleet(self) -> None:
        with tempfile.TemporaryDirectory() as folder:
            file = Path(folder) / "fleet"
            for content, expected, accept in (
                (COMMON, COMMON, True),
                (FIRST, FIRST, False),
                (COMMON + b" ", COMMON, False),
                (b"{}", b"{}", False),
            ):
                file.write_bytes(content)
                settings = {"DP_PAGES_FLEET_CAPABILITIES_FILE": str(file),
                            "DP_PAGES_FLEET_CAPABILITIES_SHA256": hashlib.sha256(expected).hexdigest()}
                with patch.dict(os.environ, settings):
                    if accept:
                        await check_fleet(DIST, [FIRST, SECOND])
                    else:
                        with self.assertRaises(ValueError):
                            await check_fleet(DIST, [FIRST, SECOND])

    async def test_running_reader(self) -> None:
        image = "sha256:" + "a" * 64
        labels = {"com.docker.compose.project": "dp1349", "com.docker.compose.service": "pages-enrollment-reader"}
        case = {"Name": "/fixture", "Image": image, "State": {"Running": True},
                "Config": {"Entrypoint": ENTRY, "Labels": labels, "Env": ["A=1"]},
                "HostConfig": {"LogConfig": {"Type": "none"}, "PortBindings": {}, "Privileged": False},
                "Mounts": [{"Type": "bind", "Source": "/fixture", "Destination": MOUNT, "RW": False}]}
        with patch.dict(os.environ, APP_COMPOSE_PROJECT="dp1349"), patch("serving.command", return_value=b"1"):
            deploy = Compose()
            with patch.object(deploy, "inspect", return_value=case):
                await deploy.verify("fixture", image, {"A": "1"}, "/fixture")
                for key, value in (("Image", "other"), ("Mounts", []), ("Name", "/other")):
                    with patch.dict(case, {key: value}), self.assertRaises(ValueError):
                        await deploy.verify("fixture", image, {"A": "1"}, "/fixture")
                with self.assertRaises(ValueError):
                    await deploy.verify("fixture", image, {"A": "2"}, "/fixture")

    def test_target_projection(self) -> None:
        target = dict(host="db", port=5432, database="metadata", schema="public",
                      credential_ref="admin", reader_credential_ref="reader")
        projected = coordinates({"metadata_target": target})
        self.assertEqual(json.loads(projected), {key: value for key, value in target.items() if key != "credential_ref"})
        target["reader_credential_ref"] = "admin"
        with self.assertRaises(ValueError):
            coordinates({"metadata_target": target})

    def test_pinned_serving_reference(self) -> None:
        digest = "sha256:" + "b" * 64
        for reference in ("localhost:15351/dp/server:r4@" + digest, "localhost:15351/dp/server@" + digest):
            self.assertEqual(pinned(reference), "localhost:15351/dp/server@" + digest)
        for reference in ("localhost:15351/dp/server:r4", "localhost:15351/dp/server", "server:r4@sha256:" + "B" * 64,
                          "server@sha256:" + "b" * 63, "server:r4@" + digest + "@" + digest, ":r4@" + digest):
            with self.assertRaises(ValueError):
                pinned(reference)

    def test_pod_projection(self) -> None:
        field = "DP_PAGES_ENROLLMENT_COORDINATES"
        item = {"key": "ref", "path": "ref"}
        secret = {"secretName": "reader-only", "items": [item]}
        container = {"name": "reader", "command": ["sleep", "110"],
                     "securityContext": {"allowPrivilegeEscalation": False, "readOnlyRootFilesystem": True},
                     "env": [{"name": field, "value": "{}"}],
                     "volumeMounts": [{"name": "metadata-reader", "mountPath": MOUNT, "readOnly": True}]}
        spec = {"automountServiceAccountToken": False, "restartPolicy": "Never", "activeDeadlineSeconds": 120,
                "containers": [container], "volumes": [{"name": "metadata-reader", "secret": secret}]}
        with patch.dict(os.environ, PAGES_READER_SECRET="reader-only"):
            validate_mount(spec, "ref")
            validate_environment(spec, {field: "{}"})
            with self.assertRaises(ValueError):
                validate_mount(spec, "wrong")
            with self.assertRaises(ValueError):
                validate_mount(dict(spec, automountServiceAccountToken=True), "ref")
            with self.assertRaises(ValueError):
                validate_environment(spec, {field: '{"host":"other"}'})

    def test_installed_cli_under_host_lock(self) -> None:
        with tempfile.TemporaryDirectory() as folder:
            env = dict(os.environ, DP_PAGES_CUSTODY_LOCK_FILE=folder + "/lock",
                       PAGES_STORE_HOME=str(DIST), PAGES_DEPLOYMENT="compose", APP_COMPOSE_PROJECT="dp1349",
                       DP_PAGES_STORE_PROFILE=folder + "/absent")
            env.pop("DP_PAGES_CUSTODY_INHERITED", None)
            result = subprocess.run(["deploy/pages/enroll", "--installation",
                                     "00000000-0000-0000-0000-000000000001"],
                                    env=env, timeout=15, capture_output=True, check=False)
            self.assertEqual((result.returncode, result.stdout, result.stderr), (1, b"", FAILURE))
            self.assertTrue(Path(folder, "lock").exists())
            usage = subprocess.run(["deploy/pages/enroll", "--installation", "invalid"], env=env,
                                   timeout=15, capture_output=True, check=False)
            self.assertEqual((usage.returncode, usage.stdout, usage.stderr),
                             (2, b"", b"Usage: dp-pages-store <command> <options>\n"))


if __name__ == "__main__":
    unittest.main()
