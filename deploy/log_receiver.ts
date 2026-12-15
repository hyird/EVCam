#!/usr/bin/env bun
/**
 * Minimal zero-dependency EVCam diagnostic log receiver behind Nginx (Bun + TypeScript).
 *
 * Stores gzipped logs OUTSIDE the public static web root (default: /var/lib/evcam-logs)
 * so uploaded logs can never be browsed or downloaded publicly; inspect them over SSH
 * with `zless /var/lib/evcam-logs/<id>.log.gz`.
 *
 * Example Nginx config (inside the evcam.a-z.xin server block; define zone in http{}):
 *     # http { limit_req_zone $binary_remote_addr zone=evcam_log:10m rate=3r/m; }
 *     location = /logs/upload {
 *         limit_req zone=evcam_log burst=2 nodelay;
 *         client_max_body_size 4m;
 *         proxy_pass http://127.0.0.1:18080/logs/upload;
 *         proxy_request_buffering on;
 *         proxy_read_timeout 20s;
 *     }
 *
 * Example systemd service (/etc/systemd/system/evcam-log-receiver.service):
 *     [Unit]
 *     Description=EVCam Diagnostic Log Receiver
 *     After=network.target
 *
 *     [Service]
 *     Type=simple
 *     ExecStart=/root/.bun/bin/bun run /opt/evcam/log_receiver.ts --dir /var/lib/evcam-logs
 *     Restart=on-failure
 *     RestartSec=3
 *
 *     [Install]
 *     WantedBy=multi-user.target
 */

import { randomBytes } from "node:crypto";
import {
  chmodSync,
  closeSync,
  fsyncSync,
  mkdirSync,
  openSync,
  readdirSync,
  renameSync,
  statfsSync,
  unlinkSync,
  writeSync,
} from "node:fs";
import { join } from "node:path";
import { parseArgs } from "node:util";
import { createGunzip } from "node:zlib";

const GZIP_MAGIC_0 = 0x1f;
const GZIP_MAGIC_1 = 0x8b;

export interface ReceiverConfig {
  host: string;
  port: number;
  dir: string;
  maxCompressedBytes: number;
  maxUncompressedBytes: number;
  maxFiles: number;
  minFreeBytes: number;
}

export function validateGzip(payload: Uint8Array, maxUncompressedBytes: number): Promise<void> {
  if (payload.byteLength < 18 || payload[0] !== GZIP_MAGIC_0 || payload[1] !== GZIP_MAGIC_1) {
    return Promise.reject(new Error("Payload is not a valid gzip stream"));
  }
  const { promise, resolve, reject } = Promise.withResolvers<void>();
  const gunzip = createGunzip();
  let total = 0;
  let settled = false;

  const fail = (err: Error) => {
    if (settled) return;
    settled = true;
    gunzip.destroy();
    reject(err);
  };

  gunzip.on("data", (chunk: Buffer) => {
    total += chunk.byteLength;
    if (total > maxUncompressedBytes) {
      fail(new Error("Decompressed log exceeds limit"));
    }
  });
  gunzip.on("error", (err) => fail(new Error(`Invalid gzip stream: ${err.message}`)));
  gunzip.on("end", () => {
    if (settled) return;
    settled = true;
    resolve();
  });
  gunzip.end(Buffer.from(payload.buffer, payload.byteOffset, payload.byteLength));
  return promise;
}

export class LogStore {
  constructor(
    private readonly dir: string,
    private readonly maxFiles: number,
    private readonly minFreeBytes: number,
  ) {
    mkdirSync(dir, { recursive: true });
  }

  save(payload: Uint8Array): string {
    this.pruneIfNeeded();
    const fsStats = statfsSync(this.dir);
    const freeBytes = Number(fsStats.bavail) * Number(fsStats.bsize);
    if (freeBytes < this.minFreeBytes + payload.byteLength) {
      throw new Error("Insufficient disk space");
    }

    const stamp = new Date().toISOString().replace(/[-:]/g, "").replace("T", "_").slice(0, 15);
    const id = `${stamp}_${randomBytes(3).toString("hex")}`;
    const target = join(this.dir, `${id}.log.gz`);
    const temp = join(this.dir, `.upload-${id}-${randomBytes(4).toString("hex")}.tmp`);

    let fd: number | null = null;
    try {
      fd = openSync(temp, "wx", 0o640);
      let written = 0;
      while (written < payload.byteLength) {
        written += writeSync(fd, payload, written, payload.byteLength - written);
      }
      fsyncSync(fd);
      closeSync(fd);
      fd = null;
      chmodSync(temp, 0o640);
      renameSync(temp, target);
      return id;
    } catch (err) {
      if (fd !== null) {
        try {
          closeSync(fd);
        } catch {}
      }
      try {
        unlinkSync(temp);
      } catch {}
      throw err;
    }
  }

  private pruneIfNeeded(): void {
    if (this.maxFiles <= 0) return;
    const files = readdirSync(this.dir)
      .filter((name) => name.endsWith(".log.gz"))
      .sort();
    const excess = files.length - (this.maxFiles - 1);
    for (let i = 0; i < excess; i++) {
      try {
        unlinkSync(join(this.dir, files[i]));
      } catch {}
    }
  }
}

function jsonResponse(status: number, body: Record<string, string>): Response {
  return new Response(`${JSON.stringify(body)}\n`, {
    status,
    headers: { "Content-Type": "application/json; charset=utf-8" },
  });
}

export function startServer(config: ReceiverConfig) {
  const store = new LogStore(config.dir, config.maxFiles, config.minFreeBytes);
  return Bun.serve({
    hostname: config.host,
    port: config.port,
    maxRequestBodySize: config.maxCompressedBytes + 1024,
    async fetch(req) {
      const url = new URL(req.url);
      if (url.pathname !== "/logs/upload") {
        return jsonResponse(404, { error: "not found" });
      }
      if (req.method !== "POST") {
        return jsonResponse(405, { error: "method not allowed" });
      }
      const declaredLength = req.headers.get("content-length");
      if (declaredLength !== null) {
        const parsed = Number(declaredLength);
        if (!Number.isFinite(parsed) || parsed <= 0) {
          return jsonResponse(400, { error: "invalid content-length" });
        }
        if (parsed > config.maxCompressedBytes) {
          return jsonResponse(413, { error: "payload too large" });
        }
      }

      let payload: Uint8Array;
      try {
        payload = new Uint8Array(await req.arrayBuffer());
      } catch {
        return jsonResponse(400, { error: "failed to read body" });
      }
      if (payload.byteLength === 0) {
        return jsonResponse(400, { error: "empty body" });
      }
      if (payload.byteLength > config.maxCompressedBytes) {
        return jsonResponse(413, { error: "payload too large" });
      }

      try {
        await validateGzip(payload, config.maxUncompressedBytes);
      } catch (err) {
        const message = err instanceof Error ? err.message : "invalid gzip";
        return jsonResponse(400, { error: message });
      }

      try {
        const id = store.save(payload);
        const version = req.headers.get("x-evcam-version") ?? "-";
        const model = req.headers.get("x-evcam-model") ?? "-";
        console.log(`saved id=${id} bytes=${payload.byteLength} version=${version} model=${model}`);
        return jsonResponse(201, { id });
      } catch {
        return jsonResponse(507, { error: "storage unavailable" });
      }
    },
  });
}

if (import.meta.main) {
  const { values } = parseArgs({
    args: Bun.argv.slice(2),
    options: {
      host: { type: "string", default: "127.0.0.1" },
      port: { type: "string", default: "18080" },
      dir: { type: "string", default: "/var/lib/evcam-logs" },
      "max-compressed-mb": { type: "string", default: "4" },
      "max-uncompressed-mb": { type: "string", default: "32" },
      "max-files": { type: "string", default: "500" },
      "min-free-mb": { type: "string", default: "512" },
    },
  });

  const config: ReceiverConfig = {
    host: values.host!,
    port: Number(values.port),
    dir: values.dir!,
    maxCompressedBytes: Number(values["max-compressed-mb"]) * 1024 * 1024,
    maxUncompressedBytes: Number(values["max-uncompressed-mb"]) * 1024 * 1024,
    maxFiles: Number(values["max-files"]),
    minFreeBytes: Number(values["min-free-mb"]) * 1024 * 1024,
  };

  const server = startServer(config);
  console.log(`Listening on http://${server.hostname}:${server.port}/logs/upload -> ${config.dir}`);
}
