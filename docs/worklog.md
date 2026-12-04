# Nhật ký công việc

Ghi theo thứ tự thời gian, mục mới nhất ở trên cùng. Mỗi phần việc xong thì thêm một mục: làm gì, kiểm chứng ra sao (kết quả thật), quyết định đáng nhớ, việc còn dở. Không lặp lại nội dung tài liệu; chỉ trỏ tới nó.

---

## 2026-12-04 — Merge nhánh `chore/agent-pipeline` vào `main`

**Làm:** merge `main` vào nhánh để giải xung đột (chỉ `docs/worklog.md`, giữ cả hai phía), rồi merge `--no-ff` vào `main`. Theo yêu cầu của chủ dự án sau khi nhánh qua review độc lập (3 lỗi P1 đã sửa ở commit `70765f4`, review lại APPROVE có điều kiện).

**CI sau merge:** lần chạy đầu trên `main` (`da9e8d9`) đỏ ở job `backend` sau 72 giây (các job `contracts`, `web` xanh); log cần đăng nhập GitHub nên chưa biết test nào hỏng. Chạy lại trên nhánh tạm với cùng code: xanh cả ba job. Kết luận tạm: có test chập chờn (chưa xác định được). Nghi ngờ nhất là test phụ thuộc thời gian: `GatewayRedisDownTest` (dừng container Redis, đòi trả lời dưới 3 giây) và hai test khoá tạm đồng thời của `identity` (TC-ACC-039). Lần sau CI đỏ ở `backend`, đọc log trước khi chạy lại.

**Điều kiện còn lại, chủ dự án làm:** bật branch protection cho `main` trên GitHub (cấm force push, cấm xoá). Allowlist và hook chỉ là lớp nhắc nhở (ADR-0002 đã ghi thật điều này). Allowlist mới chưa thử với phiên Claude chạy tự động (`run-pipeline.ps1`). `docs/backlog.md` chưa có; lần chạy `/deliver` đầu sẽ tạo.

**Còn dở (P2 của review):** hook vẫn lách được bằng cách đặt lệnh trong chuỗi message; allowlist không khớp vài lệnh agent được dặn chạy (kiểm DDL, JSON Schema, oasdiff); `git-manager` và `implementer` lệch nhau khi rebase xung đột; ADR-0002 còn ghi chưa có CI (nay đã có GitHub Actions).

---

## 2026-12-01 — Review độc lập M1 qua các cổng của `/deliver`, sửa P0/P1 (nhánh `fix/M1-review-findings`)

**Làm:** chạy các cổng review của `/deliver` (ADR-0002) cho phần M1 đã code (`identity`, `api-gateway`, web, CI) và nhánh `chore/agent-pipeline`; sửa mọi P0/P1; review lại.

**Lỗi nặng tìm ra (74 test cũ không bắt được), đã sửa:**
- **P0** `identity`: xác minh challenge nội bộ không kiểm chủ sở hữu, nên OTP gửi về máy người khác duyệt được giao dịch. Nay bắt buộc `customerId` (hợp đồng `internal.yaml` 0.2.0, phá tương thích, chưa có consumer).
- P1 `identity`: gửi đồng thời vượt khoá tạm; hai cách dò SĐT đã đăng ký qua challenge giả.
- P1 `api-gateway`: Redis chết thì request treo khoảng 60 giây (thiếu timeout); rate limit theo IP tin `X-Forwarded-For` do client đặt (sửa ở BFF).
- P1 web: open redirect qua `?next`; một tab cũng mất phiên vì hai lần làm mới đồng thời.
- P1 pipeline: allowlist cho chạy `node`/`python`/`docker` tuỳ ý; hook lọt vài dạng force push và cho qua khi lỗi.

**Kiểm chứng:**
- `gradle build --rerun-tasks`: 84 test (identity 54, gateway 9, platform 21), 0 lỗi; 6 test của lỗi P0/P1 backend thấy đỏ trước khi sửa.
- Web: 15 test `node --test`, lint, build đạt ở máy (12 test đầu đã chạy thêm trên bản sao sạch `node:22`).
- `scripts/e2e-m1.mjs` trên code đã sửa: 35/35 bước đạt.
- Hook pipeline: self-test 58 ca đạt. Allowlist mới **chưa thử** với phiên Claude headless.
- Review lại: code `identity`, `api-gateway`, web **APPROVE**; pipeline **APPROVE có điều kiện** (bật branch protection trước khi chạy headless).

**Lệch pipeline:** để tiết kiệm hạn mức, người điều phối tự sửa lỗi P1 cuối của soát tài liệu (SQL khoá tạm trong data model) và đổi tên hai test sang TC-ACC-039.

**Còn dở (P2 trở xuống, chưa sửa):**
- `identity`: gửi lại OTP kiểm giới hạn không nguyên tử (spam SMS); khi `notification` lỗi, quên mật khẩu lộ SĐT qua 503/201 (cần xử lý trước khi có adapter thật, M5); chưa giới hạn tần suất theo thiết bị (FR-43).
- `api-gateway`: body chunked lọt giới hạn kích thước; lỗi 413/404/5xx không theo dạng Problem; `/actuator/prometheus` đòi JWT; chưa đặt timeout tới `identity`; fail-open chưa thành tham số.
- Web: `route.ts` chưa có unit test; action trong CI ghim theo tag.
- Pipeline: hook vẫn lách được bằng cách đặt lệnh trong chuỗi message; allowlist không khớp vài lệnh agent được dặn chạy; `git-manager` và `implementer` lệch nhau khi rebase xung đột.
- Tài liệu: challenge `FACE` chưa mô hình hoá; UI spec lệch bản code; JWKS chưa có trong hợp đồng.
- M1 theo design §12.4 còn thiếu Helm, mesh, observability đầy đủ; chưa có Playwright. OQ mới: OQ-053, OQ-054.

---

## 2026-11-30 — CI tối thiểu (M1) trên nhánh `chore/M1-ci`

**Làm:** `.github/workflows/ci.yml` (GitHub Actions), chạy mỗi lần push, ba job: `backend` (JDK 21 + `gradle build` 8.14, Testcontainers dùng Docker của runner), `contracts` (Redocly 2.73.0 lint mọi OpenAPI theo service), `web` (Node 22: `npm ci`, lint, build). Nhánh tách từ `feat/M1-web`.

**Kiểm chứng (diễn tập ở local, trong container):**
- `gradle clean build --no-build-cache` bằng `gradle:8.14-jdk21`: BUILD SUCCESSFUL, 74 test, 0 lỗi, 0 bỏ qua.
- Redocly 2.73.0: 5 file OpenAPI hợp lệ.
- Bản sao sạch của web trên Linux, `node:22`: `npm ci`, lint, build đạt.
- `actionlint`: không có lỗi.
- `gradlew` thử trong `eclipse-temurin:21-jdk` vẫn lỗi chứng chỉ TLS khi tải Gradle trên mạng này, nên CI gọi `gradle` trực tiếp; wrapper vẫn chưa được chạy thử.

**Push và chạy trên GitHub (2026-12-01):** lần push đầu bị từ chối vì Personal Access Token không có quyền `workflow` (bắt buộc khi thêm hoặc sửa file trong `.github/workflows/`); chủ dự án đã cấp quyền, push thành công. Lần chạy đầu trên commit `d571a50` đạt cả ba job: `contracts` 13 giây, `web` khoảng 1 phút, `backend` 3 phút 20 giây.

**Chưa làm:** CI chưa chạy e2e (`scripts/e2e-m1.mjs`), chưa kiểm JSON Schema event và thay đổi phá tương thích hợp đồng, chưa deploy. Chưa bật branch protection (cấu hình trên GitHub, chủ dự án quyết).

---

## 2026-11-26 — Chạy thử end-to-end M1 (trên nhánh `feat/M1-web`)

**Làm:** chạy cả lát cắt thật: Postgres, Kafka, Redis, `identity` và `api-gateway` (jar trong `eclipse-temurin:21-jre`, thêm vào `docker-compose.yml` profile `apps`), web `next start` trỏ vào gateway. Kịch bản `source-code/scripts/e2e-m1.mjs` giả lập trình duyệt có cookie. Bỏ `output: "standalone"` của web (chưa có Dockerfile, chỉ gây cảnh báo khi `next start`).

**Kiểm chứng:**
- 35/35 bước đạt: chuyển hướng khi chưa đăng nhập; cookie thiết bị, CSRF, phiên đều HttpOnly + SameSite=Lax; CSP và HSTS; POST thiếu CSRF bị 403; đăng ký (thiếu đồng ý → `CONSENT_REQUIRED`), body trả trình duyệt không có token; thiết bị và đồng ý; đăng xuất; sai mật khẩu; đăng nhập thiết bị đã biết không cần OTP; thiết bị mới qua OTP; BFF tự làm mới phiên; đổi mật khẩu thu hồi phiên khác, giữ phiên hiện tại; quên và đặt lại mật khẩu thu hồi mọi phiên; gateway không định tuyến `/internal/**`, chặn `/me` khi không có token; BFF không chuyển đường dẫn ngoài danh sách.
- Outbox của `identity`: 2 `CustomerRegistered` và 16 `AuditRecorded`, tất cả đã relay; đọc được `CustomerRegistered` dạng CloudEvents trên topic `identity.events`.
- Lần chạy đầu 33/34: một bước của kịch bản sai, không phải lỗi hệ thống. Sau khi đặt lại mật khẩu, access token JWT cũ còn dùng được tới khi hết hạn (tối đa 5 phút); refresh token thì đã bị thu hồi. Đúng FR-31 và design §10; đã sửa kịch bản kiểm cả hai ý.

**Lưu ý:** cửa sổ 5 phút ở trên là đánh đổi có chủ đích của JWT không trạng thái: khách đổi mật khẩu vì nghi bị lộ thì kẻ đang giữ access token vẫn dùng được tới 5 phút.

**Chưa kiểm:** giao diện thật trong trình duyệt (kịch bản chỉ gọi BFF như trình duyệt, không render trang, không kiểm accessibility); test Playwright cho TC-ACC-085..089; nhiều tab làm mới cùng lúc (OQ-037); chạy trên HTTPS (cookie `Secure`).

---

## 2026-11-25 — UI F-ACC-01 và web BFF (M1) trên nhánh `feat/M1-web`

**Làm:**
- `docs/ui/features/F-ACC-01-dang-ky-dang-nhap.md`: 9 màn hình (đổi SĐT chưa thiết kế, chờ F-ACC-02), ánh xạ 15 mã lỗi. Quyết định: OTP nằm cùng màn hình với mật khẩu vì API không có bước chỉ xác minh OTP; gửi lại mã khi đăng nhập thiết bị mới phải gọi lại `login`, nên mật khẩu chỉ giữ trong state của trang.
- `source-code/frontend/apps/web` (Next.js 15.5, Tailwind): trang đăng ký, đăng nhập (kèm bước OTP thiết bị mới), quên mật khẩu, tài khoản, đổi mật khẩu, thiết bị và đồng ý. BFF là một route handler proxy có danh sách cho phép: token chỉ nằm trong cookie httpOnly, CSRF kiểu double-submit, dấu vân tay thiết bị là UUID trong cookie httpOnly, làm mới phiên một lần khi gặp 401. CSP, HSTS qua `next.config.ts`.

**Kiểm chứng:** `tsc --noEmit`, `eslint`, `next build` đều sạch. **Chưa chạy end-to-end** với `identity` và `api-gateway` thật (bị ngắt giữa lúc build jar); chưa có test tự động cho web.

**Lệch so với design system:** registry của shadcn/ui bị mạng công ty chặn, nên component viết tay bằng Tailwind (giữ tên và hành vi); không dùng react-hook-form + Zod; ô OTP là một ô 6 chữ số thay vì 6 ô; font hệ thống thay cho Be Vietnam Pro (tải Google Fonts lúc build có thể bị chặn).

**Còn dở:** chạy thử end-to-end; test UI (Vitest) và E2E (Playwright) TC-ACC-085..089; làm mới phiên nhiều tab có thể mất phiên (OQ-037); CSP còn `'unsafe-inline'` cho script; nội dung điều khoản là trang giữ chỗ (OQ-050).

---
## 2026-11-11 — `api-gateway` (M1) trên nhánh `feat/M1-api-gateway`

Chủ dự án chọn để phiên này làm tiếp (thay vì luồng `/deliver` của ADR-0002). Nhánh tách từ `feat/F-ACC-01-identity-service`, nên cũng chưa merge: hai nhánh chờ review độc lập.

**Làm:** `gateways/api-gateway` (Spring Cloud Gateway, WebFlux): định tuyến `/api/v1/auth/**`, `/api/v1/me/**`, `/api/v1/challenges` tới `identity`; kiểm JWT ES256 bằng JWKS của `identity` và đúng issuer; rate limit theo IP của khách trên Redis (cửa sổ cố định, lỗi Redis thì cho qua); giới hạn kích thước request; lỗi do gateway trả có dạng Problem. `/internal/**` và JWKS không được định tuyến.

**Kiểm chứng:** 7/7 test (`GatewayTest`, identity giả bằng HTTP server của JDK, Redis thật): công khai đi qua, thiếu/sai chữ ký/sai issuer/hết hạn bị chặn với đúng mã, token hợp lệ đi qua kèm `Authorization`, `/internal/**` trả 404, path traversal trả 400, request thứ 6 trong cửa sổ bị `429` có `Retry-After`, request quá cỡ bị `413`.

**Phát hiện:** tôi viết bộ chặn path traversal riêng (lo `/api/v1/auth/../../internal/...` lọt qua rồi được Tomcat của identity chuẩn hoá thành `/internal/...`). Bỏ thử bộ chặn thì test vẫn đạt: tường lửa mặc định của Spring Security (StrictServerWebExchangeFirewall) đã chặn. Đã xoá bộ chặn thừa, siết test về đúng mã 400 để giữ hành vi này nếu sau này ai tắt tường lửa.

**Chưa làm / chưa kiểm:** chưa chạy cùng `identity` thật (mới test với identity giả); `traceparent` sang service phía sau dựa vào Micrometer tracing, chưa kiểm; lỗi 404/413 do Spring trả chưa có dạng Problem đầy đủ (`code`, `traceId`); số liệu rate limit và kích thước là giả định (OQ-036); `max-trusted-index` = 1 phụ thuộc cách web BFF đặt `X-Forwarded-For`, cần kiểm khi có web.

---

## 2026-11-10 — Service `identity` (F-ACC-01) trên nhánh `feat/F-ACC-01-identity-service`

**Bối cảnh git:** giữa chừng phát hiện nhánh `chore/agent-pipeline` (ADR-0002, do phiên khác tạo, chưa merge): không commit thẳng `main`, merge sau khi qua cổng review độc lập. Phần việc này vì vậy nằm trên nhánh tính năng, **đã push, chưa merge**: chưa qua cổng code-reviewer.

**Làm:**
- `services/identity`: 15 endpoint theo hợp đồng (đăng ký, đăng nhập, xác minh thiết bị mới, làm mới phiên, đăng xuất, quên/đặt lại/đổi mật khẩu, đổi SĐT, thiết bị, đồng ý, challenge, xác minh challenge nội bộ) và JWKS. Migration `V1__identity.sql` sinh tự động từ DDL của data model.
- `platform-starter-web`: kiểm JWT cho mọi service có resource server (lỗi xác thực trả Problem `UNAUTHENTICATED`/`TOKEN_EXPIRED`); `params.retryAfterSeconds` tự ra header `Retry-After`. `platform-starter-observability` (chỉ gom dependency). Convention Gradle cho service (`bootJar`).
- Hợp đồng `identity/public.yaml` v0.2.1 (`/challenges` trả `CHALLENGE_REQUIRED`), SRS F-ACC-01 v0.5, README của `source-code`.

**Kiểm chứng (container `gradle:8.14-jdk21`, Postgres + Kafka + Redis thật qua Testcontainers):**
- `gradle clean build`: đạt, 67/67 test (core 6, messaging 7, web 8, `DomainRulesTest` 21, `IdentityApiTest` 25). Phủ 51 trong 64 TC của F-ACC-01 (chi tiết ở đầu file test case).
- Lần chạy đầu 1 test fail do lỗi của test (quên thời gian chờ gửi lại 30 giây), không phải của code; đã sửa test.
- Phá thử hai chỗ (bỏ thu hồi family khi refresh token bị dùng lại; bỏ challenge giả cho SĐT đã đăng ký): đúng 2 test tương ứng fail; đã khôi phục.
- Redocly lint `identity/public.yaml`: hợp lệ.

**Quyết định / phát hiện:**
- Challenge giả (SĐT đã đăng ký khi đăng ký, SĐT không có tài khoản khi quên mật khẩu) phải đếm lượt nhập như thật; nếu không, kẻ dò chỉ cần nhập một mã sai là phân biệt được. Bộ đếm của challenge giả nằm ở Redis.
- Khoá tạm (FR-17) làm lộ SĐT có tài khoản, vì SĐT không tồn tại không bao giờ bị khoá. Đã ghi thêm vào OQ-036.
- Access token hết hạn đúng tại `exp` (không có độ trễ cho phép), để khớp AC-27.
- Khoá ký JWT cấu hình bằng JWK (`AUTH_JWT_PRIVATE_JWK`), không phải PEM; thiếu khoá thì sinh khoá tạm, bị cấm ở profile `prod`.
- Quy tắc che tên trong event (`displayMasked`) là giả định từ ví dụ duy nhất của data model, gói trong một hàm (OQ-009, OQ-047).
- Lỗi công cụ: heredoc của Bash làm mất một lớp dấu gạch chéo ngược trong chuỗi regex Java. Compiler bắt được 2 chỗ; chỗ thứ ba vẫn compile được (thành một escape hợp lệ khác) nên phải dò tay. Từ đó ghi file Java bằng công cụ Write.

**Chưa kiểm / còn dở:**
- Chưa qua review độc lập; chưa chạy service thật qua docker compose (mới chạy trong test).
- Chưa có: adapter thật tới `notification` (M5), luồng khuôn mặt (F-ACC-02) nên đổi SĐT chỉ test được bằng cách ghi DB, thu hồi phiên chủ động khi nhân viên khoá tài khoản (F-BO-02), job dọn token và challenge hết hạn, ẩn danh dữ liệu.
- 13 TC chưa tự động: TC-ACC-011 (OQ-024), E2E 085..089 (chưa có web), NFR 090..094; TC-ACC-081 (audit) mới phủ 2 trong 9 thao tác.
- Giới hạn tần suất dùng cửa sổ cố định; một khoá ký, chưa xoay vòng khoá (đều có ghi chú `ponytail:` trong code).
- Commit `596a526` trên `main` đã kéo nhầm `.claude/settings.json` của phiên khác (file bật plugin, không có bí mật).

---

## 2026-11-10 — Bộ agent và luồng phát triển tự động (ADR-0002)

**Quyết định của chủ dự án (qua hộp hỏi):** git trunk-based + nhánh tính năng, merge `--no-ff` sau khi qua cổng (thay cho push thẳng `main`); agent chỉ dừng khi bị chặn; quyền dùng allowlist + chặn lệnh nguy hiểm (không dùng bypassPermissions).

**Làm:**
- `.claude/skills/deliver/SKILL.md`: điều phối một hạng mục backlog qua 3 cổng (tài liệu, test, review), giới hạn số vòng sửa, xử lý bị chặn, trả `PIPELINE_STATUS`.
- `.claude/agents/`: `spec-author`, `doc-reviewer`, `implementer`, `test-engineer`, `code-reviewer`, `git-manager`, mỗi agent nạp sẵn skill dự án tương ứng và trả báo cáo theo khuôn cố định.
- Hàng rào: `.claude/settings.json` (allowlist, deny, `acceptEdits`), hook `.claude/hooks/guard.mjs`.
- `source-code/scripts/gradle.sh` (build container JDK 21 từ Git Bash), `scripts/run-pipeline.ps1` (headless, mỗi vòng một phiên mới). ADR-0002; cập nhật CLAUDE.md, `source-code/README.md`, `.gitignore`.

**Kiểm chứng:**
- `node .claude/hooks/guard.mjs --self-test`: 24/24 ca (13 lệnh phải chặn, 9 lệnh phải cho qua, commit trên `main` bị chặn và trên nhánh thì không). Chạy hook với JSON stdin thật: commit ở thư mục gốc (`main`) exit 2, ở worktree nhánh exit 0, JSON hỏng thì cho qua.
- `bash source-code/scripts/gradle.sh build` từ worktree: BUILD SUCCESSFUL, 24 task, gồm test Testcontainers của messaging.
- `claude -p` (haiku) trong worktree thấy đủ 6 agent và skill `deliver`. Cũng từ lần chạy này: rule deny `Write(...)` không có tác dụng (đã bỏ, chỉ giữ `Edit(...)`), và workspace chưa được trust nên headless bỏ qua allowlist.
- Frontmatter của 6 agent: đủ trường, `name` khớp tên file, skill tham chiếu đều có. `run-pipeline.ps1` parse được trên PowerShell 5.1 (lưu UTF-8 có BOM).

**Chưa kiểm / còn dở:**
- Chưa chạy `/deliver` từ đầu đến cuối. Lần chạy đầu sẽ tự tạo `docs/backlog.md`.
- Cần chủ dự án chạy `claude` tương tác ở gốc repo một lần để trust workspace, nếu không chế độ headless không dùng được allowlist.
- Hook soát nhánh theo cwd của tool: `git -C <khác> commit` hoặc `cd khác && git commit` không bị soát.
- Chưa có CI/PR (máy chưa có `gh`); điều kiện chuyển sang PR ghi ở ADR-0002.

---

## 2026-11-10 — Quyết định phạm vi; test case F-ACC-01

**Quyết định của chủ dự án (qua hộp hỏi):** làm toàn bộ dự án theo mốc M1 → M7; SRS Draft coi là đã duyệt để code (chỗ chưa quyết thành tham số cấu hình, giữ trong open-questions); tự commit và push sau mỗi phần đã kiểm chứng. Đã ghi vào CLAUDE.md.

**Làm:**
- `docs/test-cases/F-ACC-01-dang-ky-dang-nhap.md`: 64 TC (UNIT 6, INTEGRATION 3, API 45, E2E 5, NFR 5); thêm mục F-ACC-01 vào `traceability.md`.
- SRS F-ACC-01 lên v0.4: sửa AC-07 (tiền đề "hai challenge hợp lệ cùng SĐT" mâu thuẫn FR-12 và `uq_challenge_active`).
- `docs/open-questions.md`: OQ-052 (`action`/`target` của audit), 51 câu mở.

**Kiểm chứng (script):** 64 TC; cả 43 FR, 10 BR, 15 ST, 9 EV, 7 NFR và 53 AC đều được ít nhất một TC trích.

**Còn dở:** TC-ACC-011 bị chặn (OQ-024); TC-ACC-004, 065, 067 chặn một phần (quy tắc che tên, luồng khuôn mặt). Ca E2E chưa có chi tiết màn hình vì chưa có đặc tả UI. Chưa có code test nào.

---

## 2026-11-04 — Cập nhật tiến độ và commit

- Thêm bảng "Tiến độ" vào `README.md`, cập nhật dòng trạng thái ở `README.md` và `CLAUDE.md` (trước đó vẫn ghi "chưa có code ứng dụng").
- Commit và push gộp ba phần: SRS F-ACC-01 v0.3 (sửa), data model `identity`, hợp đồng API/event F-ACC-01.

---

## 2026-11-04 — Hợp đồng API & event cho F-ACC-01

**Làm:**
- `contracts/openapi/identity/public.yaml` v0.2: 13 endpoint mới (đăng ký, đăng nhập, xác minh đăng nhập thiết bị mới, làm mới phiên, đăng xuất, quên/đặt lại mật khẩu, đổi mật khẩu, đổi SĐT, thiết bị, đồng ý); `createChallenge` mở rộng (`factor` tuỳ chọn, thêm `CHANGE_PHONE`).
- `contracts/openapi/identity/internal.yaml` (xác minh challenge giao dịch), `contracts/openapi/notification/internal.yaml` (gửi OTP), `contracts/events/identity/CustomerRegistered/v1.json`, `CustomerUpdated/v1.json`.
- `common.yaml`: 6 mã lỗi mới (`INVALID_CREDENTIALS`, `ACCOUNT_TEMP_LOCKED`, `ACCOUNT_LOCKED`, `PHONE_ALREADY_REGISTERED`, `CONSENT_REQUIRED`, `OTP_SEND_FAILED`), `Problem503`, mô tả `params` mới.
- `docs/design/2026-11-04-ewallet-api.md`: bảng Auth & identity viết lại, bảng mã lỗi, hai dòng API nội bộ, danh mục event. SRS F-ACC-01 lên v0.3 (mục 4.2 trỏ tới hợp đồng). `docs/open-questions.md`: OQ-047..051 (50 câu mở; P1 vẫn 6).

**Đối chiếu (chỉ dựa trên SRS và các service tiêu thụ, vì chưa có đặc tả UI cho F-ACC-01):**
- Nhu cầu dữ liệu, 17 dòng: ✅ 3, ➕ 10, ❓ 4.
- Mã lỗi (SRS §6), 15 mã: ✅ 8, ➕ 6 mã mới, ➖ 1 (`FORBIDDEN` do CSRF là của BFF, không có endpoint `identity` nào trả).
- Event, 9 dòng: ➕ 5, ❓ 2, ➖ 2 (audit và cảnh báo vận hành không thuộc hợp đồng này).

**Kiểm chứng:**
- Redocly lint: 5 file OpenAPI hợp lệ (payment, wallet, identity public và internal, notification internal). Lần đầu 2 file nội bộ thiếu `security`, đã sửa. Hai lỗi cố ý (example sai kiểu, bỏ response 4xx) đều bị lint bắt.
- Ajv strict 2020-12: 4 schema event compile được, example hợp lệ, example thiếu trường bắt buộc bị từ chối; thêm 5 ca vi phạm của `CustomerRegistered` (SĐT chưa chuẩn hoá, 8 chữ số, `displayMasked` rỗng hoặc dài 65, `customerId` không phải UUID) đều bị từ chối, field lạ được chấp nhận.
- oasdiff so với bản trước của `identity/public.yaml`: 19 "breaking", gồm 18 dòng cùng một thay đổi (6 mã `ErrorCode` mới × 3 response của `/challenges`) và 1 dòng `createChallenge` đổi thành `oneOf`.

**Thay đổi phá tương thích:** không phá ở mức dữ liệu truyền. 18 dòng là thêm giá trị vào `ErrorCode`, đã khai báo "có thể mở rộng", quy ước cho phép. `oneOf` giữ request cũ `{purpose: P2P, payload}` hợp lệ, nhưng kiểu của client sinh tự động sẽ khác; chưa có client nào sinh từ v0.1 nên chấp nhận.

**Quyết định / phát hiện:**
- `verifyChallenge` nhận `payload` thay vì `payloadHash` (api doc cũ): để `payment` không phải biết cách chuẩn hoá để băm giống `identity`; trả thêm `factor`.
- Lỗ hổng ở luồng tiền: không có gì chặn client nộp challenge OTP khi lệnh đòi `FACE` (OQ-049). Hợp đồng đã cho `payment` đủ dữ liệu để chặn, nhưng F-PAY-03 chưa nói.
- `identity` phải tính `displayMasked` (tên đầy đủ không được lên Kafka) nên phụ thuộc quy tắc che tên chưa chốt (OQ-047, OQ-009).
- `createChallenge` cho `CHANGE_PHONE` gửi OTP tới SĐT mới (FR-35), khác `P2P` luôn gửi tới SĐT đăng ký của khách (FR-41).
- Thêm `notification/internal.yaml` dù không có trong yêu cầu ban đầu, vì `identity` không code được nếu thiếu hợp đồng gửi OTP.

**Chưa kiểm / còn dở:**
- Luồng khuôn mặt (nộp ảnh, xác thực) chưa có hợp đồng: thuộc F-ACC-02, OQ-028. `/me/phone` nhận `faceChallengeId` đã xác thực đạt mà chưa có cách để challenge đó đạt.
- Chưa có hợp đồng: `GET /me` (OQ-048), `POST /me/consents` (OQ-041), thông báo bảo mật không phải OTP (OQ-051), nội dung điều khoản (OQ-050).
- Chưa sinh client, chưa có contract test. Chưa có đặc tả UI của F-ACC-01.

---

## 2026-11-04 — Data model `identity` theo SRS F-ACC-01

**Làm:**
- Viết lại mục `identity` trong `docs/design/2026-11-04-ewallet-data-model.md` (dòng 440–821): ERD, 10 truy vấn chính, khối lượng, ghi chú thiết kế từng bảng, ẩn danh dữ liệu cá nhân.
- Thay đổi chính: `customer` thêm `version`/`updated_at` (event cần `aggregateversion`) và kiểm chuẩn hoá SĐT, họ tên; `device.trusted` → `trusted_at`; `refresh_token` thêm hạn tuyệt đối của family; `otp_challenge` thêm `superseded_at`, 13 `CHECK` chặn tổ hợp vô nghĩa và `uq_challenge_active` (tối đa một challenge còn sống cho cùng đối tượng và nội dung lệnh, bảo vệ FR-12 ở DB); `consent` chỉ thêm (`REVOKE UPDATE, DELETE`).
- Cập nhật SRS F-ACC-01 lên v0.2 (ghi chú ST-10, mở rộng OQ-039). `docs/open-questions.md`: thêm OQ-045, OQ-046 (45 câu mở; P1 vẫn 6).

**Kiểm chứng:**
- DDL tách từ chính tài liệu, chạy trên PostgreSQL 16 với `identity_svc` làm chủ bảng: tạo được 6 bảng, 4 index.
- 75 ca đạt, 0 lỗi: 48 ca vi phạm bị chặn đúng loại lỗi và đúng tên ràng buộc/cột, 11 ca hợp lệ, 16 kiểm tra hành vi của các câu truy vấn nguyên tử (xoay vòng token, thu hồi family, lượt nhập OTP, claim `consumerRef`, bộ đếm khoá).
- Lần chạy đầu 2 ca fail do lỗi bộ kiểm tra (Postgres trả chuỗi rỗng thay vì NULL cho tên ràng buộc ở lỗi `NOT NULL`), đã sửa bộ kiểm tra; DDL không đổi.
- Bỏ thử `uq_challenge_active`: đúng 3 ca fail. Role ẩn danh `consent` (SELECT + UPDATE (ip, user_agent)) sửa được hai cột đó, bị từ chối khi sửa `granted` hoặc xoá.

**Quyết định / phát hiện:**
- Đếm số lần gửi OTP và `resendAfter` để ở Redis, không ở DB: nếu đếm theo hàng `otp_challenge` thì SĐT chưa đăng ký không có hàng, hành vi giới hạn tần suất khác nhau và dò được tài khoản (mâu thuẫn FR-02, FR-32). Đổi lại, Redis khởi động lại thì mất bộ đếm (OQ-046).
- `code_hash` là HMAC có khoá và có `id` trong dữ liệu băm, vì mã chỉ có 10^6 giá trị; băm không khoá bị dò ngược ngay nếu lộ DB. Cụ thể hoá thêm so với design §10 ("hash").
- Bỏ cột `email` (không FR nào dùng), `trusted_at` thay `trusted`: không phá tương thích vì chưa có dữ liệu thật.

**Chưa kiểm / còn dở:**
- Cách ẩn danh `customer.phone` chưa quyết (đụng `ck_customer_phone` và OQ-039).
- Bảng đếm gửi OTP bền (OQ-046) và gắn challenge `CHANGE_PHONE` với SĐT mới (OQ-045) chưa quyết.
- Chưa có Flyway migration; chỉ là thiết kế.

---

## 2026-11-04 — SRS F-ACC-01 Đăng ký & đăng nhập (Draft v0.1)

**Làm:**
- `docs/srs/features/F-ACC-01-dang-ky-dang-nhap.md`: 8 use case, 43 FR, 10 BR, 15 ST (tài khoản, challenge, refresh token), 9 EV, 7 NFR, 53 AC, 15 câu hỏi mở.
- Phạm vi gồm cả cơ chế challenge OTP dùng chung (FR-09..14, FR-41, FR-42), vì F-PAY-03 đã giao phần này cho F-ACC-01.
- `docs/srs/index.md`: trỏ tới spec, sửa cột "liên quan" của F-ACC-01 (bỏ `FR-LIM`, thêm `FR-ID-04`, `NFR-S-01..04`, `NFR-L-03`), ghi lịch sử.
- `docs/open-questions.md`: thêm OQ-030..044 (28 → 43 câu mở; P1 vẫn 6).

**Kiểm chứng (bằng script, chưa có người duyệt):**
- Cả 77 ID (43 FR + 10 BR + 15 ST + 9 EV) đều có ít nhất một AC; không AC nào trỏ tới ID không tồn tại; AC đánh số liên tục 1..53.
- Lần chạy đầu bắt được hai chỗ hở và đã sửa: ST-03 chưa có AC, ma trận ghi ST-06 được phủ nhưng AC-01 và AC-23 chưa trỏ tới nó.
- ID OQ-030..044 khớp 15 câu hỏi trong spec (Q1..Q15), không trùng.

**Quyết định / phát hiện:**
- Phụ thuộc vòng: đổi SĐT (FR-ID-06) cần xác thực khuôn mặt của F-ACC-02, trong khi F-ACC-02 cần F-ACC-01. Cách xử lý: chỉ UC-06 phụ thuộc F-ACC-02 khi chạy.
- Lỗ hổng nghiệp vụ tìm ra khi viết: khách chưa eKYC không có ảnh mặt để so nên không đổi được SĐT (OQ-033); `customer.phone` duy nhất kể cả tài khoản đã đóng nên SĐT không đăng ký lại được (OQ-039); nhiều tab làm mới cùng refresh token có thể làm mất phiên (OQ-037); ví mở bất đồng bộ nên ngay sau đăng ký có thể chưa có ví (OQ-042).
- Mặc định bảo thủ đã chọn và gắn nhãn `[Giả định]`/`[Cần xác nhận]`: chống dò SĐT đã đăng ký, không gửi OTP khi sai mật khẩu, kiểm trạng thái tài khoản sau mật khẩu, tài khoản `CLOSED` báo `INVALID_CREDENTIALS`.
- Mọi giá trị tham số `auth.*` (trừ `auth.access.ttl` = 5 phút từ design) chưa chốt; số trong AC là minh hoạ.

**Chưa kiểm / còn dở:**
- Spec chưa được duyệt; 15 câu hỏi mở, trong đó 7 câu P2 chặn từng FR (OQ-030, 031, 032, 033, 037, 039, 042).
- API doc và contract chưa khớp spec: thiếu 4 endpoint (quên/đặt lại mật khẩu, đổi mật khẩu, đổi SĐT), `register/verify` thiếu `termsVersion` và `deviceFingerprint`, 6 mã lỗi mới chưa có trong `common.yaml`, `purpose` của `/challenges` mới có `P2P`. Việc cho skill `api-contract`.
- Data model chưa có trạng thái `SUPERSEDED` cho challenge (ST-10); việc cho `data-model-design`.
- Chưa có UI spec, test case, hay hợp đồng cho F-ACC-01.
- AC-08 (ép lỗi ghi outbox) cần cơ chế ép lỗi, vẫn bị OQ-024 chặn.

---

## 2026-11-04 — M1: nền tảng `platform` + hạ tầng local

**Làm:**
- Khung Gradle (Java 21, Spring Boot 3.5.7), `buildSrc` giữ phiên bản thư viện.
- `platform-starter-core`: `Money`, UUIDv7, `Sensitive`, `ErrorCode`/`PlatformException`, chặn `@FakeProvider` ở profile `prod`.
- `platform-starter-web`: Problem (RFC 9457) có `code`/`traceId`; tham số `IdempotencyKey` bắt buộc.
- `platform-starter-messaging`: outbox + relay, inbox, consumer idempotent, retry + DLT, dọn bảng, migration `outbox`/`inbox`/`shedlock`.
- `docker-compose.yml` (Postgres, Kafka KRaft, Schema Registry, Redis) và script tạo 14 database.
- `common.yaml`: thêm mã `INTERNAL_ERROR`. `.gitattributes`. `source-code/README.md`. Mục "Lệnh" trong CLAUDE.md.

**Kiểm chứng:**
- `gradle clean build` trong container `gradle:8.14-jdk21`: qua, 20/20 test (core 6, web 7, messaging 7 với Postgres + Kafka thật qua Testcontainers).
- Phá thử phần chặn trùng của inbox: đúng test `redeliveredEventIsHandledOnce` fail, rồi hoàn tác.
- Compose: 4 service healthy; Kafka gửi/nhận được 1 message; Redis `PONG`; Schema Registry trả danh sách rỗng.
- Lint Redocly 3 file OpenAPI sau khi sửa `common.yaml`: hợp lệ.

**Quyết định / phát hiện:**
- Lỗi tìm ra khi kiểm tra: `payment_svc` vào được `ledger_db` (PUBLIC có CONNECT mặc định). Đã thêm `revoke connect ... from public`, kiểm lại bị từ chối.
- Nâng Testcontainers lên 1.21.4 (override trong `buildSrc`) vì Docker Engine 29 từ chối API version của 1.21.3.
- Không viết service `identity`: chưa có SRS cho đăng ký/đăng nhập, mà CLAUDE.md cấm code tính năng chưa có SRS được duyệt. Luồng outbox → Kafka → consumer được chứng minh bằng test tích hợp trong starter.

**Chưa kiểm / còn dở:**
- `./gradlew` chưa chạy thử (mạng chèn chứng chỉ TLS khi tải Gradle từ GitHub); mọi build dùng container.
- Chưa có: security resource server, observability starter (chưa có `traceparent` trong event), serializer Schema Registry, `api-gateway`, frontend, Helm, CI, mesh.
- OQ-027 vẫn mở, chặn phần hạ tầng/CI của M1.

---

## 2026-11-04 — README.md

Thêm `README.md` ở gốc repo (commit `78003a2`). Chưa chạy thử lệnh lint trong README bằng cú pháp PowerShell `${PWD}`.

---

## 2026-11-04 — Bộ tài liệu thiết kế và skill (commit `38318fb`)

**Làm:** requirements v0.2 (110 yêu cầu), ADR-0001 (14 microservice), design/data model/API, SRS index (24 tính năng) + đặc tả F-PAY-03, UI F-PAY-03 + design system, 55 test case + ma trận truy vết, `open-questions.md` (28 câu mở), hợp đồng OpenAPI/event cho phần P2P, 8 skill trong `.claude/skills/`, CLAUDE.md.

**Kiểm chứng:** DDL data model chạy được trên Postgres 16; hợp đồng OpenAPI qua Redocly lint; schema event qua Ajv strict 2020-12 (kèm thử từ chối example thiếu trường).

**Phát hiện đã sửa:** partition làm hỏng unique idempotency của `payment_order`; thiếu ràng buộc trong data model; API doc mâu thuẫn 422 với 200+`failureCode`; 3 lỗi trong skill SRS.

**Còn dở:** 28 câu hỏi mở, 6 câu P1 (OQ-002, 003, 004, 006, 024, 027); SRS F-PAY-03 v0.2 chưa được duyệt.
