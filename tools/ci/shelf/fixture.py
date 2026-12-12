"""Synthetic documents and loopback HTTP fixture. Requires ReportLab."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import zipfile, hashlib, json
from reportlab.pdfgen.canvas import Canvas
import uuid
c = Canvas('sample.pdf')
for i in range(10):
    c.drawString(40, 600, f'Synthetic page {i}')
    c.showPage()
c.save()
with zipfile.ZipFile('sample.epub', 'w') as z:
    z.writestr('mimetype', 'application/epub+zip')
    z.writestr('META-INF/container.xml', '<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>')
    z.writestr('book.opf', '<package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="i"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Ocean</dc:title><dc:language>en</dc:language><dc:identifier id="i">test</dc:identifier></metadata><manifest><item id="a" href="a.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="a"/></spine></package>')
    z.writestr('a.xhtml', '<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Test</title></head><body>' + '<p>Ocean.</p>' * 800 + '</body></html>')
data = {}
books = []
for ext, name in [('epub', '바다의 기록'), ('pdf', '달 관찰 일지')]:
    b = open('sample.' + ext, 'rb').read()
    h = hashlib.sha256(b).hexdigest()
    data['/PureReader-position-pr1_' + h + '.json'] = json.dumps(dict(v=1, id=str(uuid.uuid4()), s=3 if ext == 'pdf' else 0, o=0 if ext == 'pdf' else 1800, f=0.3, sig='')).encode()
    data['/PureReader-book-' + h + '.' + ext] = b
    books.append(dict(sha256=h, name=name + '.' + ext, size=len(b)))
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
        self.send_response(200)
        self.send_header('Content-Length', str(len(b)))
        self.send_header('ETag', '"1"')
        self.end_headers()
        self.wfile.write(b)
server = ThreadingHTTPServer(('127.0.0.1', 0), Server)
with open('port', 'w') as port:
    port.write(str(server.server_port))
server.serve_forever()
