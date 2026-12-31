// The web survey link uses a fragment on /. Native callbacks are handled by their platforms.
function handler(event) {
    var request = event.request;
    if (request.method === 'GET' || request.method === 'HEAD') {
        switch (request.uri) {
            case '/':
            case '/access/invite':
            case '/access/confirmed':
            case '/access/callback':
                request.uri = '/index.html';
                break;
        }
    }
    return request;
}
