import re
import unittest
from pathlib import Path


class MemoryAlloyTest(unittest.TestCase):
    def test_jvm_scrape_has_loopback_target_for_every_production_slot(self):
        repository = Path(__file__).resolve().parents[2]
        compose = (repository / "docker-compose.prod.yml").read_text()
        alloy = (repository / "deploy/monitoring/memory.alloy.example").read_text()
        jvm_scrape = alloy.split('prometheus.scrape "yeogido_jvm" {', 1)[1]
        jvm_scrape = jvm_scrape.split('prometheus.relabel "yeogido_jvm" {', 1)[0]
        targets = re.findall(
            r'\{\s*"__address__"\s*=\s*"([^"]+)"\s*,\s*'
            r'"service"\s*=\s*"yeogido"\s*,\s*"slot"\s*=\s*"([^"]+)"\s*,?\s*\}',
            jvm_scrape,
        )

        expected_targets = []
        for slot in ("app", "app-blue", "app-green"):
            service = compose.split(f"\n  {slot}:\n", 1)[1]
            service = re.split(r"\n  \w", service, maxsplit=1)[0]
            port = re.search(r'- "(?:127\.0\.0\.1:)?(\d+):8080"', service)
            self.assertIsNotNone(port, f"{slot} host port")
            expected_targets.append((f"127.0.0.1:{port[1]}", slot))

        self.assertCountEqual(targets, expected_targets)
        self.assertRegex(jvm_scrape, r'metrics_path\s*=\s*"/actuator/prometheus"')
        self.assertIn("basic_auth {", jvm_scrape)
        self.assertIn("prometheus.relabel.yeogido_jvm.receiver", jvm_scrape)
