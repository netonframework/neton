import copy
from datetime import datetime, timezone
from email.message import Message
import hashlib
from io import BytesIO
import json
from pathlib import Path
import unittest
from unittest.mock import Mock, call, patch
from urllib.error import HTTPError
from urllib.response import addinfourl

from verify_release_baseline import CENTRAL, fetch, validate, verify_metadata, verify_online, verify_source_lock, verify_toolchain, verify_source_revisions


class ReleaseBaselineTest(unittest.TestCase):
    def setUp(self):
        self.manifest = json.loads(Path(__file__).with_name("release-baseline.json").read_text())

    def test_committed_inventory_and_source_lock(self):
        validate(self.manifest)
        verify_source_lock(self.manifest, Path(__file__).with_name("protocol-sources.lock").read_text())

    def test_missing_and_duplicate_components_rejected(self):
        for change in (lambda m: m["components"].pop(),
                       lambda m: m["components"].append(m["components"][0])):
            manifest = copy.deepcopy(self.manifest)
            change(manifest)
            with self.assertRaises(ValueError):
                validate(manifest)

    def test_missing_artifact_rejected(self):
        self.manifest["components"][0]["artifacts"].pop()
        with self.assertRaises(ValueError):
            validate(self.manifest)

    def test_mixed_framework_versions_rejected(self):
        component = next(c for c in self.manifest["components"] if c["name"] == "neton")
        component["artifacts"][0]["version"] = "1.0.0"
        with self.assertRaises(ValueError):
            validate(self.manifest)

    def test_dynamic_and_preview_versions_rejected(self):
        for version in ("latest.release", "0.+", "[0.3,1.0)", "0.4.1-SNAPSHOT", "1.0.0-beta1"):
            with self.subTest(version=version):
                manifest = copy.deepcopy(self.manifest)
                manifest["components"][0]["artifacts"][0]["version"] = version
                with self.assertRaises(ValueError):
                    validate(manifest)

    def test_branch_name_instead_of_commit_rejected(self):
        self.manifest["components"][0]["revision"] = "main"
        with self.assertRaises(ValueError):
            validate(self.manifest)

    def test_compiler_drift_rejected(self):
        with self.assertRaises(ValueError):
            verify_toolchain(self.manifest, '[versions]\nkotlin = "2.0.0"\nksp = "2.3.12"')

    def test_lightweight_and_annotated_tags_use_commit_revision(self):
        for annotated in (False, True):
            def lookup(repository, tag):
                component = next(c for c in self.manifest["components"] if c["repository"] == repository)
                ref = "refs/tags/" + tag
                if annotated:
                    return "0" * 40 + "\t" + ref + "\n" + component["revision"] + "\t" + ref + "^{}\n"
                return component["revision"] + "\t" + ref + "\n"
            self.assertEqual(10, len(verify_source_revisions(self.manifest, lookup)))

    def test_missing_and_moved_tags_rejected(self):
        for result in ("", "0" * 40 + "\trefs/tags/io-v0.4.1\n"):
            with self.assertRaises(ValueError):
                verify_source_revisions(self.manifest, lambda repository, tag: result)

    def test_pom_identity_checked_even_with_valid_digest(self):
        data = b'<project xmlns="http://maven.apache.org/POM/4.0.0"><groupId>com.netonstream</groupId><artifactId>wrong</artifactId><version>0.4.1</version></project>'
        artifact = {"name": "io", "version": "0.4.1", "sha256": {"pom": hashlib.sha256(data).hexdigest()}}
        with self.assertRaisesRegex(ValueError, "POM identity"):
            verify_metadata(artifact, "pom", data)

    def test_missing_or_duplicate_source_lock_rows_rejected(self):
        text = Path(__file__).with_name("protocol-sources.lock").read_text()
        for value in ("", text + text.splitlines()[0] + "\n", text.replace("io ", "unknown ")):
            with self.assertRaises(ValueError):
                verify_source_lock(self.manifest, value)

    def fixture(self, metadata):
        data = json.dumps(metadata).encode()
        artifact = {"name": "io", "version": "0.4.1",
                    "sha256": {"module": hashlib.sha256(data).hexdigest()}}
        return artifact, data

    def metadata(self):
        return {"component": {"group": "com.netonstream", "module": "io", "version": "0.4.1"},
                "variants": [{"name": "metadataApiElements"}]}

    def test_valid_metadata(self):
        artifact, data = self.fixture(self.metadata())
        self.assertEqual([], verify_metadata(artifact, "module", data))

    def test_tampering_rejected(self):
        artifact, data = self.fixture(self.metadata())
        with self.assertRaisesRegex(ValueError, "digest mismatch"):
            verify_metadata(artifact, "module", data + b" ")

    def test_wrong_identity_empty_variants_and_dynamic_dependency_rejected(self):
        for change in (lambda m: m["component"].update(version="0.4.0"),
                       lambda m: m.update(variants=[]),
                       lambda m: m["variants"][0].update(dependencies=[{
                           "group": "com.netonstream", "module": "http", "version": {"requires": "0.+"}}]),
                       lambda m: m["variants"][0].update({"available-at": {
                           "group": "com.netonstream", "module": "io-jvm", "version": "0.4.0"}})):
            metadata = self.metadata()
            change(metadata)
            artifact, data = self.fixture(metadata)
            with self.assertRaises(ValueError):
                verify_metadata(artifact, "module", data)

    def test_unavailable_central_is_failure_not_skip(self):
        def unavailable(url):
            raise OSError("repository unavailable")
        with self.assertRaises(OSError):
            verify_online(self.manifest, unavailable)

    def response_at(self, url):
        response = Mock(status=200)
        response.geturl.return_value = url
        response.read.return_value = b"fixed bytes"
        context = Mock()
        context.__enter__ = Mock(return_value=response)
        context.__exit__ = Mock(return_value=False)
        return context

    def test_only_pinned_central_429_retries(self):
        url = CENTRAL + "io/0.4.1/io-0.4.1.pom"
        error = HTTPError(url, 429, "Too Many Requests", {}, None)
        with patch("verify_release_baseline.CENTRAL_OPENER.open",
                   side_effect=[error, self.response_at(url)]) as open_url, \
             patch("verify_release_baseline.time.sleep") as sleep:
            self.assertEqual(fetch(url), b"fixed bytes")
            self.assertEqual(open_url.call_args_list, [call(url, timeout=30)] * 2)
            sleep.assert_called_once_with(30)

    def test_failed_retry_and_unrelated_error_remain_failure(self):
        url = CENTRAL + "io/0.4.1/io-0.4.1.pom"
        for origin, status, times in ((url, 429, 3), (url, 404, 1), ("https://other.example/io.pom", 429, 1)):
            with self.subTest(origin=origin, status=status), \
                 patch("verify_release_baseline.CENTRAL_OPENER.open",
                       side_effect=HTTPError(origin, status, "error", {}, None)) as open_url, \
                 patch("verify_release_baseline.time.sleep") as sleep:
                with self.assertRaises(HTTPError):
                    fetch(url)
                self.assertEqual(open_url.call_count, times)
                self.assertEqual(sleep.call_args_list, [call(30), call(60)][:times - 1])

    def test_redirect_is_not_followed_even_to_same_central_origin(self):
        url = CENTRAL + "io/0.4.1/io-0.4.1.pom"
        for destination in (url + "?redirected", "https://other.example/io.pom"):
            with self.subTest(destination=destination):
                headers = Message()
                headers["Location"] = destination
                redirect = addinfourl(BytesIO(), headers, url, 302)
                redirect.msg = "Found"
                # Mock only the wire so urllib's real redirect/error dispatch runs.
                with patch("urllib.request.HTTPSHandler.https_open", return_value=redirect) as https_open, \
                     patch("verify_release_baseline.time.sleep") as sleep:
                    with self.assertRaises(HTTPError) as rejected:
                        fetch(url)
                    self.assertEqual(rejected.exception.code, 302)
                    self.assertEqual(https_open.call_count, 1)
                    self.assertEqual(https_open.call_args.args[0].full_url, url)
                    sleep.assert_not_called()

    def test_noncentral_request_and_mismatched_success_url_fail_closed(self):
        url = CENTRAL + "io/0.4.1/io-0.4.1.pom"
        foreign = "https://other.example/io.pom"
        context = self.response_at(url + "?different")
        with patch("verify_release_baseline.CENTRAL_OPENER.open", return_value=context) as open_url, \
             patch("verify_release_baseline.time.sleep") as sleep:
            with self.assertRaisesRegex(ValueError, "pinned Central origin"):
                fetch(foreign)
            open_url.assert_not_called()
            with self.assertRaisesRegex(ValueError, "Unexpected response URL"):
                fetch(url)
            open_url.assert_called_once_with(url, timeout=30)
            context.__enter__.return_value.read.assert_not_called()
            sleep.assert_not_called()

    def test_retry_after_delta_and_http_date_are_honored(self):
        url = CENTRAL + "io/0.4.1/io-0.4.1.pom"
        now = datetime(2026, 12, 12, 12, 0, 0, tzinfo=timezone.utc)
        for header, delay in (("45", 45), ("Sat, 12 Dec 2026 12:00:50 GMT", 50),
                              ("invalid", 30), ("Sat, 12 Dec 2026 11:59:59 GMT", 30)):
            with self.subTest(header=header), \
                 patch("verify_release_baseline.datetime", wraps=datetime) as clock, \
                 patch("verify_release_baseline.CENTRAL_OPENER.open", side_effect=[
                     HTTPError(url, 429, "Too Many Requests", {"Retry-After": header}, None), self.response_at(url),
                 ]) as open_url, patch("verify_release_baseline.time.sleep") as sleep:
                clock.now.return_value = now
                self.assertEqual(fetch(url), b"fixed bytes")
                self.assertEqual(open_url.call_args_list, [call(url, timeout=30)] * 2)
                sleep.assert_called_once_with(delay)

    def test_large_retry_after_fails_without_sleeping_or_retrying_early(self):
        url = CENTRAL + "io/0.4.1/io-0.4.1.pom"
        for header in ("91", "9" * 5000):
            with self.subTest(header_size=len(header)), \
                 patch("verify_release_baseline.CENTRAL_OPENER.open", side_effect=HTTPError(
                     url, 429, "Too Many Requests", {"Retry-After": header}, None)) as open_url, \
                 patch("verify_release_baseline.time.sleep") as sleep:
                with self.assertRaises(HTTPError):
                    fetch(url)
                open_url.assert_called_once_with(url, timeout=30)
                sleep.assert_not_called()

    def test_online_backoff_budget_is_shared_across_metadata_files(self):
        artifact = self.manifest["components"][0]["artifacts"][0]
        name, version = artifact["name"], artifact["version"]
        pom, module = (f"{CENTRAL}{name}/{version}/{name}-{version}.{extension}" for extension in ("pom", "module"))
        with patch("verify_release_baseline.CENTRAL_OPENER.open", side_effect=[
            HTTPError(pom, 429, "Too Many Requests", {"Retry-After": "60"}, None), self.response_at(pom),
            HTTPError(module, 429, "Too Many Requests", {"Retry-After": "31"}, None),
        ]) as open_url, patch("verify_release_baseline.time.sleep") as sleep, \
             patch("verify_release_baseline.verify_metadata", return_value=[]) as verify:
            with self.assertRaises(HTTPError) as rejected:
                verify_online(self.manifest)
            self.assertEqual(rejected.exception.geturl(), module)
            self.assertEqual(open_url.call_args_list, [call(pom, timeout=30)] * 2 + [call(module, timeout=30)])
            sleep.assert_called_once_with(60)
            verify.assert_called_once_with(artifact, "pom", b"fixed bytes")


if __name__ == "__main__":
    unittest.main()
