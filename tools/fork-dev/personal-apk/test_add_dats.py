import io
import os
import tempfile
import unittest
import urllib.error
import zipfile

import add_dats
import carry_personal

LIST = b'clrmamepro (\n\tname "x"\n)\n\ngame (\n\tname "y"\n)\n'


class AddDats(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.apk = os.path.join(self.tmp.name, "a.apk")
        with zipfile.ZipFile(self.apk, "w") as z:
            z.writestr("AndroidManifest.xml", b"m")
        self.src = os.path.join(self.tmp.name, "dats")
        os.mkdir(self.src)

    def write(self, name, data=LIST):
        with open(os.path.join(self.src, name), "wb") as f:
            f.write(data)

    def names(self, path=None):
        with zipfile.ZipFile(path or self.apk) as z:
            return set(z.namelist())

    def test_all_four_are_packed_once_under_their_keys(self):
        for key in ("WS", "WSC", "NGP"):
            self.write(key + ".dat")
        self.write("SNK - Neo Geo Pocket Color.dat")
        self.assertEqual(["NGP", "NGPC", "WS", "WSC"], add_dats.add(self.apk, self.src))
        for key in add_dats.DATS:
            self.assertIn("assets/personal/dats/%s.dat" % key, self.names())
        self.assertEqual([], add_dats.add(self.apk, self.src))

    def test_nothing_is_written_when_one_is_missing_or_wrong(self):
        for key in ("WS", "WSC", "NGP"):
            self.write(key + ".dat")
        with self.assertRaises(add_dats.DatError):
            add_dats.add(self.apk, self.src)
        self.write("NGPC.dat", b"<html>503</html>")
        with self.assertRaises(add_dats.DatError):
            add_dats.add(self.apk, self.src)
        self.assertEqual({"AndroidManifest.xml"}, self.names())

    def test_a_failed_download_is_tried_again(self):
        calls = []

        def opener(request, timeout):
            calls.append(request.full_url)
            if len(calls) < 3:
                raise urllib.error.URLError("503")
            return io.BytesIO(LIST)

        self.assertEqual(LIST, add_dats.download("https://example.invalid/x", pause=0, opener=opener))
        self.assertEqual(3, len(calls))

    def test_the_lists_are_carried_to_the_next_apk(self):
        for key in add_dats.DATS:
            self.write(key + ".dat")
        add_dats.add(self.apk, self.src)
        new = os.path.join(self.tmp.name, "b.apk")
        with zipfile.ZipFile(new, "w") as z:
            z.writestr("AndroidManifest.xml", b"m")
        self.assertEqual(4, carry_personal.carry(self.apk, new))
        self.assertIn("assets/personal/dats/WSC.dat", self.names(new))


if __name__ == "__main__":
    unittest.main()
