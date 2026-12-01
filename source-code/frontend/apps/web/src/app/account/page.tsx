"use client";

import Link from "next/link";
import { useRouter } from "next/navigation";
import { useState } from "react";
import { Alert, AuthCard } from "@/components/ui";
import { api, Problem } from "@/lib/api";
import { problemMessage } from "@/lib/messages";

/** UI F-ACC-01.S-09 — Tài khoản (tạm, D4): chưa có SRS trang chủ ví, chưa có GET /me (OQ-048). */
export default function AccountPage() {
  const router = useRouter();
  const [pending, setPending] = useState(false);
  const [problem, setProblem] = useState<Problem>();

  async function logout() {
    setPending(true);
    setProblem(undefined);
    const res = await api("auth/logout", { method: "POST" });
    setPending(false);
    // BFF luôn xoá cookie; 401 = phiên phía server đã hết. Lỗi khác: phiên phía server có thể chưa thu hồi, phải báo.
    if (res.ok || res.problem.code === "UNAUTHENTICATED" || res.problem.code === "TOKEN_EXPIRED") {
      return router.replace("/login");
    }
    setProblem(res.problem);
  }

  return (
    <AuthCard title="Tài khoản">
      {problem && <Alert>{problemMessage(problem)}</Alert>}
      <nav className="flex flex-col divide-y divide-border rounded-md border border-border">
        <Link href="/account/password" className="flex h-11 items-center px-4">Đổi mật khẩu</Link>
        <Link href="/account/security" className="flex h-11 items-center px-4">Bảo mật tài khoản</Link>
      </nav>
      <button type="button" onClick={logout} disabled={pending}
        className="mt-6 h-11 w-full rounded-md border border-border bg-secondary font-medium disabled:opacity-60">
        {pending ? "Đang đăng xuất…" : "Đăng xuất"}
      </button>
    </AuthCard>
  );
}
