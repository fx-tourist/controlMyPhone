import json
import secrets

TEST_DEVICE_PASSWORD = secrets.token_hex(32)
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, patch

from PIL import Image

import server


class GridZoomTests(unittest.IsolatedAsyncioTestCase):
    async def test_nested_grid_centers_match_visible_region(self):
        raw = Image.new("RGB", (1200, 540))
        device = SimpleNamespace(screen=[2400, 1080])
        with patch.object(server.manager, "pick", return_value=device), patch.object(
            server, "_capture", new=AsyncMock(return_value=(raw, "jpeg", {}))
        ):
            region = [960, 180, 1920, 900]
            opts = dict(password=TEST_DEVICE_PASSWORD, rows=3, cols=4, maxWidth=120)
            preview = await server.grid_action(action="preview", region=region, **opts)
            preview_meta = json.loads(preview[1].text)
            self.assertEqual(preview_meta["blocks"][0]["deviceCenter"], [1080, 300])
            zoom = await server.grid_action(action="zoom", region=region, block_id=6, **opts)
            zoom_meta = json.loads(zoom[1].text)
            self.assertEqual(zoom_meta["region"], [1200, 420, 1440, 660])
            self.assertEqual(zoom_meta["blocks"][0]["deviceCenter"], [1230, 460])
            self.assertEqual(zoom_meta["blocks"][-1]["deviceCenter"], [1410, 620])
            for block in zoom_meta["blocks"]:
                x, y = block["deviceCenter"]
                self.assertTrue(1200 < x < 1440 and 420 < y < 660, block)
            second = await server.grid_action(
                action="zoom", region=zoom_meta["region"], block_id=12, **opts
            )
            second_meta = json.loads(second[1].text)
            self.assertEqual(second_meta["region"], [1380, 580, 1440, 660])
            self.assertEqual(second_meta["blocks"][0]["deviceCenter"], [1387.5, 593.3])
