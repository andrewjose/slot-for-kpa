"""Offline test for build.py with a small synthetic Metadata.xml.

    python3 -I -m unittest discover -s tools/launchbox-index
"""
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import build  # noqa: E402


def game(gid, name, platform):
    return "<Game><Name>%s</Name><Platform>%s</Platform><DatabaseID>%s</DatabaseID></Game>" % (name, platform, gid)


def image(gid, kind, file, region=None):
    r = "<Region>%s</Region>" % region if region else ""
    return "<GameImage><DatabaseID>%s</DatabaseID><FileName>%s</FileName><Type>%s</Type>%s</GameImage>" % (
        gid, file, kind, r)


XML = "<LaunchBox>" + "".join([
    game(1, "Super Mario 64", "Nintendo 64"),
    image(1, "Box - Front", "m64-box-na.jpg", "North America"),
    image(1, "Cart - Front", "m64-cart-na.png", "North America"),
    image(1, "Cart - Front", "m64-cart-jp.png", "Japan"),
    image(1, "Cart - Back", "m64-cartback.png", "North America"),
    image(1, "Cart - 3D", "m64-cart3d.png", "North America"),
    game(2, "Metal Slug 3", "SNK Neo Geo MVS"),
    image(2, "Cart - Front", "ms3-cart.png", "World"),
    game(3, "Metal Slug", "SNK Neo Geo AES"),
    image(3, "Box - Front", "ms-box.jpg", "Japan"),
    game(4, "Gran Turismo 4", "Sony Playstation 2"),
    image(4, "Box - Front", "gt4-box.jpg", "North America"),
    image(4, "Disc", "gt4-disc.png", "North America"),
    game(5, "Zelda no Densetsu", "Nintendo Famicom Disk System"),
    image(5, "Disc", "zelda-disc.png", "Japan"),
    image(5, "Cart - Front", "zelda-card.png", "Japan"),
    game(6, "Some Atari Game", "Atari 2600"),
    image(6, "Box - Front", "atari.jpg"),
    game(7, "Daytona USA", "Sega Saturn"),
    image(7, "Box - Front - Reconstructed", "dt-rec.jpg", "North America"),
    image(7, "Box - Front", "dt-box.jpg", "North America"),
    "<GameAlternateName><DatabaseID>3</DatabaseID><AlternateName>Metal Slug: Super Vehicle-001</AlternateName></GameAlternateName>",
]) + "</LaunchBox>"


class BuildTest(unittest.TestCase):
    def run_build(self):
        d = tempfile.mkdtemp()
        xml = os.path.join(d, "Metadata.xml")
        with open(xml, "w", encoding="utf-8") as f:
            f.write(XML)
        out = os.path.join(d, "out")
        build.main(xml, out)
        rows = {}
        for name in os.listdir(out):
            with open(os.path.join(out, name), encoding="utf-8") as f:
                rows[name] = [l.split("\t") for l in f.read().splitlines()]
        return rows

    def test_cart_and_disc_art_in_the_optional_fourth_column(self):
        rows = self.run_build()
        n64 = rows["launchbox-n64.tsv"]
        self.assertEqual(1, len(n64))
        self.assertEqual("Super Mario 64", n64[0][0])
        self.assertEqual("North America=m64-box-na.jpg", n64[0][2])
        # Only "Cart - Front": never Back or 3D.
        self.assertEqual("Japan=m64-cart-jp.png;North America=m64-cart-na.png", n64[0][3])
        ps2 = rows["launchbox-ps2.tsv"][0]
        self.assertEqual(["Gran Turismo 4", "", "North America=gt4-box.jpg", "North America=gt4-disc.png"], ps2)

    def test_a_game_with_only_media_art_keeps_an_empty_box_column(self):
        neo = {r[0]: r for r in self.run_build()["launchbox-neogeo.tsv"]}
        self.assertEqual(["Metal Slug 3", "", "", "World=ms3-cart.png"], neo["Metal Slug 3"])
        # AES game with a box and no cart: empty fourth column, alternate name kept.
        self.assertEqual("Metal Slug: Super Vehicle-001", neo["Metal Slug"][1])
        self.assertEqual("Japan=ms-box.jpg", neo["Metal Slug"][2])
        self.assertEqual("", neo["Metal Slug"][3])

    def test_the_disk_system_prefers_cart_front_over_disc(self):
        fds = self.run_build()["launchbox-fds.tsv"][0]
        self.assertEqual("Japan=zelda-card.png", fds[3])
        self.assertEqual("", fds[2])

    def test_old_readers_still_see_three_columns_first(self):
        rows = self.run_build()
        for lines in rows.values():
            for cols in lines:
                self.assertGreaterEqual(len(cols), 3)
                self.assertTrue(cols[0])
        # reconstructed box loses to the plain box
        self.assertEqual("North America=dt-box.jpg", rows["launchbox-saturn.tsv"][0][2])
        self.assertNotIn("launchbox-atari 2600.tsv", rows)


if __name__ == "__main__":
    unittest.main()
