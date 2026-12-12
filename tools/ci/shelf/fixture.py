"""Synthetic documents and loopback HTTP fixture. Requires ReportLab."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import zipfile, hashlib, json
from reportlab.pdfgen.canvas import Canvas
import uuid, os, time
bench = bool(os.getenv("BENCH_REF"))
c = Canvas('sample.pdf', invariant=1)
for i in range(128 if bench else 10):
    c.drawString(40, 600, f'Synthetic page {i}')
    c.showPage()
c.save()
class FixtureZip(zipfile.ZipFile):
    def writestr(self, name, body):
        super().writestr(zipfile.ZipInfo(name), body)

with FixtureZip('sample.epub', 'w') as z:
    z.writestr('mimetype', 'application/epub+zip')
    z.writestr('META-INF/container.xml', '<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>')
    z.writestr('book.opf', '<package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="i"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Ocean</dc:title><dc:language>en</dc:language><dc:identifier id="i">test</dc:identifier></metadata><manifest><item id="a" href="a.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="a"/></spine></package>')
    z.writestr('a.xhtml', '<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Test</title></head><body>' + ('<p>Ocean currents follow the wind. A synthetic paragraph for pagination.</p>' * 30000 if bench else '<p>Ocean.</p>' * 800) + '</body></html>')
data = {}
books = []
for ext, name in [('epub', '바다의 기록'), ('pdf', '달 관찰 일지')]:
    b = open('sample.' + ext, 'rb').read()
    h = hashlib.sha256(b).hexdigest()
    data['/PureReader-position-pr1_' + h + '.json'] = json.dumps(dict(v=1, id=str(uuid.uuid4()), s=3 if ext == 'pdf' else 0, o=0 if ext == 'pdf' else 1800, f=0.3, sig='')).encode()
    data['/PureReader-book-' + h + '.' + ext] = b
    books.append(dict(sha256=h, name=name + '.' + ext, size=len(b)))
if bench:
    from pathlib import Path
    folder = Path("library")
    folder.mkdir()
    for i in range(32):
        b = Path('sample.pdf').read_bytes()
        b = b.replace(b'%%EOF', b'%' + b' ' * (2097152 - len(b) - 4) + bytes(f'{i:02}', 'ascii') + b'\n%%EOF')
        path = folder / f"pair-{i:02}.pdf"
        path.write_bytes(b)
        books.append(dict(sha256=hashlib.sha256(b).hexdigest(), name=f"remote-{i}.pdf", size=len(b)))
    for i in range(992):
        (folder / f"text-{i:03}.txt").write_text(f"Record {i}\n" * 120)
    with zipfile.ZipFile('sample.epub') as source, FixtureZip('receive.epub', 'w') as dest:
        for name in source.namelist():
            dest.writestr(name, source.read(name))
        dest.writestr('large.bin', bytes(96 * 1024 * 1024))
    b = Path("receive.epub").read_bytes()
    h = hashlib.sha256(b).hexdigest()
    data['/PureReader-book-' + h + '.epub'] = b
    books.append(dict(sha256=h, name='receive.epub', size=len(b)))
data['/PureReader-shelf-v1.json'] = json.dumps(dict(v=1, books=books)).encode()

class Server(BaseHTTPRequestHandler):

    def do_PUT(self):
        data[self.path] = self.rfile.read(int(self.headers['Content-Length']))
        self.send_response(201)
        self.end_headers()

    def do_HEAD(self):
        self.send_response(200)
        self.send_header('Content-Length', str(len(data[self.path])))
        self.end_headers()

    def do_GET(self):
        if self.path not in data:
            return self.send_error(404)
        b = data[self.path]
        if self.path.endswith('.pdf') and os.path.exists("partial"):
            os.unlink("partial")
            b = b[:len(b) // 2]
        self.send_response(200)
        self.send_header('Content-Length', str(len(b)))
        self.send_header('ETag', '"1"')
        self.end_headers()
        if bench and len(b) > 90000000:
            for pos in range(0, len(b), 262144):
                self.wfile.write(b[pos:pos + 262144])
                time.sleep(.002)
        else:
            self.wfile.write(b)
server = ThreadingHTTPServer(('127.0.0.1', 0), Server)
with open('port', 'w') as port:
    port.write(str(server.server_port))
server.serve_forever()
