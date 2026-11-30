const http = require('http');
const fs = require('fs');
const path = require('path');

const PORT = 3000;
const APK_PATH = path.join(__dirname, 'download', 'NeonChat.apk');

const server = http.createServer((req, res) => {
    res.setHeader('Access-Control-Allow-Origin', '*');
    if (fs.existsSync(APK_PATH)) {
        const stat = fs.statSync(APK_PATH);
        res.writeHead(200, {
            'Content-Type': 'application/vnd.android.package-archive',
            'Content-Disposition': 'attachment; filename="NeonChat.apk"',
            'Content-Length': stat.size
        });
        fs.createReadStream(APK_PATH).pipe(res);
    } else {
        res.writeHead(404, { 'Content-Type': 'text/plain' });
        res.end('APK not found');
    }
});

server.listen(PORT, '0.0.0.0', () => {
    console.log(`Fallback APK server running on port ${PORT}`);
});
