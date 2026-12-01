import { createHash } from "node:crypto";
import { cookies } from "next/headers";
import { NextRequest, NextResponse } from "next/server";
import { clientIp, trustedHops } from "@/lib/client-ip";
import { refreshOutcome } from "@/lib/refresh-outcome";
import { singleFlight } from "@/lib/single-flight";
import {
  ACCESS_COOKIE,
  AuthSession,
  cookieOptions,
  CSRF_COOKIE,
  CSRF_HEADER,
  DEVICE_COOKIE,
  REFRESH_COOKIE,
} from "@/lib/session";

/**
 * BFF: trình duyệt chỉ gọi /api/* của web; web gọi api-gateway. Chỉ chuyển các endpoint trong danh sách dưới
 * (hợp đồng contracts/openapi/identity/public.yaml). Token không bao giờ đi về trình duyệt.
 */
const GATEWAY = process.env.GATEWAY_URL ?? "http://localhost:8080";
/** Topology giả định ghi ở README (mục X-Forwarded-For). */
const PROXY_HOPS = trustedHops(process.env.TRUSTED_PROXY_HOPS);

type Rule = { method: string; auth: boolean; session?: boolean; device?: boolean };

const RULES: Record<string, Rule> = {
  "auth/register": { method: "POST", auth: false },
  "auth/register/verify": { method: "POST", auth: false, session: true, device: true },
  "auth/login": { method: "POST", auth: false, session: true, device: true },
  "auth/login/verify": { method: "POST", auth: false, session: true, device: true },
  "auth/password/forgot": { method: "POST", auth: false },
  "auth/password/reset": { method: "POST", auth: false },
  "auth/logout": { method: "POST", auth: true },
  "me/password": { method: "POST", auth: true },
  "me/devices": { method: "GET", auth: true },
  "me/consents": { method: "GET", auth: true },
};
const DEVICE_PATH = /^me\/devices\/[0-9a-fA-F-]{36}$/;

function ruleFor(path: string, method: string): Rule | undefined {
  const rule = DEVICE_PATH.test(path) ? { method: "DELETE", auth: true } : RULES[path];
  return rule && rule.method === method ? rule : undefined;
}

function problem(status: number, code: string) {
  return NextResponse.json(
    { type: `https://ewallet/errors/${code.toLowerCase().replaceAll("_", "-")}`, title: code, status, code,
      traceId: crypto.randomUUID().replaceAll("-", "") },
    { status, headers: { "content-type": "application/problem+json" } },
  );
}

type Jar = Awaited<ReturnType<typeof cookies>>;

/** Phần response của gateway được chuyển lại trình duyệt. */
type Captured = { status: number; text: string | null; contentType: string | null; retryAfter: string | null };

async function capture(res: Response): Promise<Captured> {
  return { status: res.status, text: res.status === 204 ? null : await res.text(),
    contentType: res.headers.get("content-type"), retryAfter: res.headers.get("retry-after") };
}

function toResponse(c: Captured) {
  const headers = new Headers();
  if (c.contentType) headers.set("content-type", c.contentType);
  if (c.retryAfter) headers.set("retry-after", c.retryAfter);
  return new NextResponse(c.text, { status: c.status, headers });
}

/** Refresh bị từ chối nhưng chưa hết phiên (ví dụ 429): trả nguyên cho trình duyệt. */
class RefreshRejected extends Error {
  constructor(readonly failure: Captured) {
    super(`refresh ${failure.status}`);
  }
}

function setSession(jar: Jar, session: AuthSession) {
  const refreshExpiry = new Date(session.refreshTokenExpiresAt);
  // access token sống 5 phút, nhưng cookie giữ tới hạn refresh để BFF còn token cũ mà biết phải làm mới
  jar.set(ACCESS_COOKIE, session.accessToken, cookieOptions(refreshExpiry));
  jar.set(REFRESH_COOKIE, session.refreshToken, cookieOptions(refreshExpiry));
}

function clearSession(jar: Jar) {
  jar.delete(ACCESS_COOKIE);
  jar.delete(REFRESH_COOKIE);
}

async function forward(req: NextRequest, path: string, method: string, body: unknown, token?: string) {
  const headers: Record<string, string> = { accept: "application/json" };
  if (body !== undefined) headers["content-type"] = "application/json";
  if (token) headers.authorization = `Bearer ${token}`;
  // Ghi đè XFF bằng đúng một IP khách đã kiểm: gateway lấy phần tử ngoài cùng bên phải làm khoá rate limit, nên không
  // được chép nguyên header client gửi. Next.js tự đặt XFF = IP socket khi request không có header.
  const ip = clientIp(req.headers.get("x-forwarded-for"), PROXY_HOPS);
  if (ip) headers["x-forwarded-for"] = ip;
  const traceparent = req.headers.get("traceparent");
  if (traceparent) headers.traceparent = traceparent;
  const userAgent = req.headers.get("user-agent");
  if (userAgent) headers["user-agent"] = userAgent;
  return fetch(`${GATEWAY}/api/v1/${path}`, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
    cache: "no-store",
  });
}

/**
 * Làm mới phiên. identity coi refresh token dùng lại (reuse-grace PT0S) là bị lộ và thu hồi cả family, nên các request
 * đồng thời mang cùng refresh token được gom thành một lời gọi (khoá theo SHA-256 của token); mỗi request đợi tự set
 * cookie mới vào response của mình. Chỉ 401 trả undefined (hết phiên); 5xx/mạng ném Error (502), 4xx khác ném
 * RefreshRejected để trả nguyên cho trình duyệt — cả hai không xoá phiên (refreshOutcome).
 * ponytail: single-flight chỉ trong một process; nhiều instance web, hoặc request đến sau khi refresh xong mà vẫn mang
 * cookie cũ (nhiều tab), vẫn mất phiên — thuộc OQ-037 (cần grace ở identity hoặc khoá dùng chung như Redis).
 */
async function refresh(req: NextRequest, jar: Jar): Promise<string | undefined> {
  const refreshToken = jar.get(REFRESH_COOKIE)?.value;
  if (!refreshToken) return undefined;
  const key = createHash("sha256").update(refreshToken).digest("hex");
  // Lời gọi chung dùng IP/User-Agent của request đến trước; mọi request cùng refresh token là cùng một trình duyệt.
  // Kết quả chia cho nhiều request nên đọc body một lần thành dữ liệu, không chia Response.
  const result = await singleFlight(key, async (): Promise<AuthSession | Captured | undefined> => {
    const res = await forward(req, "auth/refresh", "POST", { refreshToken });
    switch (refreshOutcome(res.status)) {
      case "session": return (await res.json()) as AuthSession;
      case "expired": return undefined;
      case "relay": return capture(res);
      default: throw new Error(`refresh ${res.status}`);
    }
  });
  if (!result) return undefined;
  if ("status" in result) throw new RefreshRejected(result);
  setSession(jar, result);
  return result.accessToken;
}

async function handle(req: NextRequest, context: { params: Promise<{ path: string[] }> }) {
  const path = (await context.params).path.join("/");
  const rule = ruleFor(path, req.method);
  if (!rule) return problem(404, "NOT_FOUND");

  const jar = await cookies();
  if (req.method !== "GET") {
    const expected = jar.get(CSRF_COOKIE)?.value;
    if (!expected || req.headers.get(CSRF_HEADER) !== expected) return problem(403, "FORBIDDEN");
  }

  let body: Record<string, unknown> | undefined;
  if (req.method === "POST") {
    const parsed = await req.json().catch(() => undefined);
    if (parsed !== undefined && (typeof parsed !== "object" || parsed === null || Array.isArray(parsed))) {
      return problem(400, "VALIDATION_ERROR");
    }
    body = parsed ?? undefined;
    if (rule.device) {
      const device = jar.get(DEVICE_COOKIE)?.value;
      if (!device) return problem(400, "VALIDATION_ERROR");
      body = { ...body, deviceFingerprint: device }; // client không tự chọn dấu vân tay thiết bị
    }
  }

  let token = rule.auth ? jar.get(ACCESS_COOKIE)?.value : undefined;
  let res: Response;
  try {
    if (rule.auth && !token) {
      token = await refresh(req, jar);
      if (!token) {
        clearSession(jar);
        return problem(401, "UNAUTHENTICATED");
      }
    }
    res = await forward(req, path, req.method, body, token);
    if (rule.auth && res.status === 401) {
      const code = (await res.clone().json().catch(() => ({}))).code;
      // Mật khẩu hiện tại sai cũng là 401 nhưng không phải hết phiên (UI S-07)
      if (code !== "INVALID_CREDENTIALS") {
        token = await refresh(req, jar);
        if (token) res = await forward(req, path, req.method, body, token);
      }
    }
  } catch (e) {
    // FR-28: đăng xuất luôn xoá cookie ở trình duyệt, kể cả khi gateway lỗi; trang Tài khoản báo lỗi vì phiên phía
    // server có thể chưa thu hồi.
    if (path === "auth/logout") clearSession(jar);
    return e instanceof RefreshRejected ? toResponse(e.failure) : problem(502, "INTERNAL_ERROR");
  }

  if (path === "auth/logout") clearSession(jar);
  if (rule.auth && res.status === 401) {
    const code = (await res.clone().json().catch(() => ({}))).code;
    if (code !== "INVALID_CREDENTIALS") clearSession(jar);
  }
  if (rule.session && res.ok) {
    setSession(jar, (await res.json()) as AuthSession);
    return NextResponse.json({ ok: true }, { status: res.status });
  }

  return toResponse(await capture(res));
}

export { handle as GET, handle as POST, handle as DELETE };
