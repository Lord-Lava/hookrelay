// A fake of the mail provider's send endpoint for the integration suite (scripts/worker-integration.ts),
// on loopback only. What it answers depends on the recipient's name, so a test chooses the behaviour with
// the address it submits. As the real provider does, it remembers each idempotency key with the request
// and the first acceptance: a repeated key returns the same id and delivers nothing more.
import { createServer, type IncomingHttpHeaders, type Server } from 'node:http';

export interface ProviderCall {
  path: string;
  headers: IncomingHttpHeaders;
  raw: string;
  mail: { from: string; to: string[]; subject: string; text: string; html: string; headers: Record<string, string> };
  /** The client closed the connection before the answer was complete. */
  aborted: boolean;
}

export class FakeMailProvider {
  readonly calls: ProviderCall[] = [];
  readonly accepted = new Map<string, { id: string; raw: string }>();
  /** How often each behaviour that happens once has happened, by recipient. */
  private readonly seen = new Map<string, number>();
  private readonly server: Server;

  constructor() {
    this.server = createServer((request, response) => {
      const chunks: Buffer[] = [];
      request.on('data', (chunk: Buffer) => chunks.push(chunk));
      request.on('end', () => {
        const raw = Buffer.concat(chunks).toString('utf8');
        const call: ProviderCall = { path: request.url ?? '', headers: request.headers, raw, mail: raw === '' ? {} as ProviderCall['mail'] : JSON.parse(raw) as ProviderCall['mail'], aborted: false };
        this.calls.push(call);
        response.on('close', () => { call.aborted = !response.writableFinished; });
        const to = call.mail.to?.[0] ?? '';
        const name = to.split('-')[0]!;
        const times = (this.seen.get(to) ?? 0) + 1;
        this.seen.set(to, times);
        const answer = (status: number, body: unknown, headers: Record<string, string> = {}) => {
          response.writeHead(status, { 'Content-Type': 'application/json', ...headers });
          response.end(JSON.stringify(body));
        };
        // The error texts quote the recipient, as the real ones can: they must reach no log.
        const refuse = (status: number, error: string, headers: Record<string, string> = {}) => answer(status, { statusCode: status, name: error, message: `refused for ${to}` }, headers);
        const accept = (): string => {
          const key = String(request.headers['idempotency-key']);
          const known = this.accepted.get(key);
          if (known !== undefined) return known.id;
          const id = crypto.randomUUID();
          this.accepted.set(key, { id, raw });
          return id;
        };
        if (request.method !== 'POST' || request.url !== '/emails') return refuse(404, 'not_found');
        if (name === 'invalid') return refuse(422, 'missing_required_field');
        if (name === 'error' && times === 1) return refuse(500, 'application_error');
        if (name === 'limited' && times === 1) return refuse(429, 'rate_limit_exceeded', { 'Retry-After': '600' });
        if (name === 'moved' && times === 1) return void response.writeHead(307, { Location: '/elsewhere' }).end();
        if (name === 'silent' && times === 1) return undefined; // accepted by nobody, answered never
        if (name === 'lost' && times === 1) {
          accept();
          return void request.socket.destroy();
        }
        if (name === 'huge') {
          accept();
          response.writeHead(200, { 'Content-Type': 'application/json' });
          const block = Buffer.alloc(65_536, ' ');
          const write = (left: number): void => {
            if (left === 0 || response.destroyed) return void response.end();
            if (response.write(block)) setImmediate(write, left - 1);
            else response.once('drain', () => write(left - 1));
          };
          return write(400);
        }
        return answer(200, { id: accept() });
      });
    });
  }

  listen(port: number): Promise<void> {
    return new Promise((resolve) => this.server.listen(port, '127.0.0.1', resolve));
  }

  close(): Promise<void> {
    this.server.closeAllConnections();
    return new Promise((resolve) => this.server.close(() => resolve()));
  }

  to(address: string): ProviderCall[] {
    return this.calls.filter((call) => call.mail.to?.[0] === address);
  }
}
