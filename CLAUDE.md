# EWallet

Ví điện tử của một tổ chức trung gian thanh toán, liên kết với tài khoản ngân hàng của khách. Giai đoạn 1 gồm: khách hàng cá nhân (B2C) trên web và back-office (CMS); tích hợp bên thứ 3 (ngân hàng, eKYC, thông báo, AML) **chỉ có interface + fake**.

Trạng thái: tài liệu đã xong cho F-ACC-01 và F-PAY-03 (đủ SRS, UI, test case, hợp đồng); **M1 (nền tảng) đang dựng** trong `source-code/` (starter `platform`, `identity`, `api-gateway`, web, CI tối thiểu; còn Helm, mesh, observability đầy đủ, Playwright; chưa có service xử lý tiền). Tiến độ từng việc ở `docs/worklog.md`; xem `source-code/README.md` để biết code đã làm và chưa làm gì.

Ngôn ngữ làm việc: **tiếng Việt**, giữ thuật ngữ kỹ thuật tiếng Anh. Code, tên bảng, tên cột, ID bằng tiếng Anh.

## Bản đồ tài liệu

| Tài liệu | Nội dung | Nguồn sự thật cho |
|---|---|---|
| `docs/requirements.md` | Yêu cầu FR/IR/NFR/PR, quyết định đã chốt, câu hỏi mở | *Cái gì* cần làm |
| `docs/adr/` | Quyết định kiến trúc (ADR-0001: microservices; ADR-0002: luồng agent + trunk-based) | Kiến trúc; ADR mới hơn thắng |
| `docs/backlog.md` | Hạng mục theo mốc, trạng thái, nhánh (do `/deliver` tạo và cập nhật) | Việc gì làm tiếp |
| `docs/design/*-design.md` | Kiến trúc, 14 service, luồng, nhất quán, bảo mật, triển khai | Service nào làm gì, giao tiếp ra sao |
| `docs/design/*-api.md` | API khách/admin/nội bộ, danh mục event, provider interface | Hợp đồng HTTP và event |
| `docs/design/*-data-model.md` | DDL theo từng service | Schema |
| `docs/srs/index.md` | 24 tính năng + 8 cross-cutting, phủ 110 yêu cầu | Ranh giới tính năng |
| `docs/srs/features/` | Đặc tả từng tính năng (FR/BR/AC) | Hành vi chi tiết |
| `docs/ui/` | Design system + đặc tả UI từng tính năng | Màn hình, trạng thái, câu chữ |
| `docs/test-cases/` | Test case từng tính năng + ma trận truy vết | Cần kiểm chứng những gì |
| `docs/worklog.md` | Nhật ký công việc theo thời gian | Đã làm gì, kiểm chứng ra sao |
| `docs/open-questions.md` | **Mọi câu hỏi mở** của mọi tài liệu (ID `OQ-NNN`), người quyết định, việc bị chặn | Còn gì chưa quyết |

Tài liệu mâu thuẫn nhau: không chọn một bên ngầm. Nêu mâu thuẫn ra, hoặc sửa tài liệu sai khi đã rõ bên nào đúng, và ghi vào lịch sử thay đổi của tài liệu đó.

## Quy trình & skill

```
requirements → srs-feature-map → srs-feature-spec ─┬→ ui-ux-spec ────────┐
                                                    ├→ data-model-design ─┴→ api-contract (contracts/)
                                                    └→ srs-test-cases → unit-test-java-nextjs
system-design-java-nextjs: kiến trúc, giao tiếp giữa service, review, ADR, scaffold
```

- Dùng skill của dự án (`.claude/skills/`) thay cho skill chung tương ứng (ví dụ ưu tiên `system-design-java-nextjs` hơn `engineering:system-design`).
- Một tính năng đi theo thứ tự: SRS → (UI, data model) → hợp đồng API → test case → code. Không code tính năng chưa có SRS.
- **SRS Draft được coi là đã duyệt để code** (quyết định của chủ dự án, 2026-11-10). Code theo mặc định ghi trong spec; chỗ chưa quyết (ngưỡng, hạn mức, lựa chọn nghiệp vụ) phải là tham số cấu hình và giữ nguyên trong `docs/open-questions.md`, không được chôn thành hằng số.
- Làm theo mốc M1 → M7 (design §12.4): mỗi mốc gồm tài liệu rồi code và test; báo cáo ở cuối mỗi mốc.
- `source-code/contracts/` (OpenAPI, JSON Schema event) là nguồn sự thật của hợp đồng khi code; `docs/design/*-api.md` là bản tổng quan, cập nhật cùng lúc.

### Luồng agent tự động (ADR-0002)

`/deliver` (skill điều phối, phiên chính) làm một hạng mục của `docs/backlog.md` từ tài liệu tới `main`:

```
git-manager start → spec-author (tài liệu thiếu) → doc-reviewer [cổng] → implementer → test-engineer [cổng]
  → code-reviewer [cổng] → worklog/backlog → git-manager finish (rebase, merge --no-ff, push) → tag m<N> cuối mốc
```

- Agent ở `.claude/agents/`. Người viết (spec-author, implementer, test-engineer) không tự duyệt; người soát (doc-reviewer, code-reviewer) chỉ đọc. Chỉ phiên chính và git-manager commit.
- Chạy không người trông (lần đầu phải chạy `claude` tương tác ở gốc repo và chấp nhận hộp trust, nếu không chế độ headless bỏ qua allowlist): `powershell -File scripts/run-pipeline.ps1` (mỗi vòng một phiên mới, dừng khi `BLOCKED`/`COMPLETE`, log ở `.pipeline-logs/`). Không mở phiên khác ghi vào repo khi luồng đang chạy.
- Hàng rào thật duy nhất: branch protection của `main` trên GitHub (chủ dự án phải bật). Allowlist/deny trong `.claude/settings.json` và hook `.claude/hooks/guard.mjs` chỉ là lớp nhắc nhở, viết vòng là lọt, không có `node` thì hook cho qua (tự kiểm: `node .claude/hooks/guard.mjs --self-test`). Headless: lệnh ngoài allowlist bị từ chối.

## Quy tắc không được vi phạm

**Tiền**
- Tiền là số nguyên đơn vị đồng (`long`/`bigint`); không bao giờ dùng `float`/`double`.
- **Chỉ service `ledger` thay đổi số dư**, theo sổ cái kép; bút toán chỉ được thêm, sửa sai bằng bút toán đảo.
- Mọi API ghi tiền bắt buộc có `Idempotency-Key`. **Tra key trước mọi kiểm tra khác** (OTP, phí, trạng thái ví).
- Gọi ngân hàng/đối tác: **ghi bước "đã gọi" trước khi gọi**; timeout thì trạng thái là `UNKNOWN`, giữ nguyên tiền đang tạm giữ. **`UNKNOWN` và `NOT_FOUND` không bao giờ tự thành "thất bại"**; chỉ câu trả lời chắc chắn của đối tác hoặc đối soát mới chốt.
- Kiểm chủ sở hữu (ví, lệnh, liên kết ngân hàng) ở service giữ dữ liệu đó.

**Kiến trúc**
- Database-per-service: không đọc/ghi DB của service khác, không khoá ngoại xuyên service. Không quyết định về tiền dựa trên bản sao dữ liệu nhận qua event.
- Event qua outbox; consumer idempotent (inbox); event có `aggregateversion`. Không đưa OTP, CCCD, số tài khoản dạng rõ lên Kafka hay vào log.
- Lời gọi nội bộ có tác dụng phụ phải idempotent; không gọi vòng giữa service.
- Fake provider bị cấm ở profile `prod`.

**Nghiệp vụ & pháp lý**
- **Không tự đặt ra quy tắc nghiệp vụ.** Chỗ yêu cầu chưa nói thì: lấy từ design (có trích dẫn), hoặc ghi `[Giả định]`, hoặc đưa vào câu hỏi mở.
- Con số pháp lý (⚖️: hạn mức, ngưỡng xác thực, thời hạn lưu trữ...) chưa được Pháp chế xác nhận → luôn là **tham số cấu hình**, không viết như sự thật.

## Quy ước ID

| Loại | Dạng | Ví dụ |
|---|---|---|
| Yêu cầu | `FR-<NHÓM>-NN`, `NFR-<X>-NN`, `IR-NN`, `PR-NN` | `FR-P2P-02` |
| Tính năng | `F-<NHÓM>-NN` | `F-PAY-03` |
| Mục trong spec | `<Tính năng>.UC/FR/BR/NFR/AC-NN` | `F-PAY-03.AC-05` |
| Màn hình | `<Tính năng>.S-NN` | `F-PAY-03.S-02` |
| Test case | `TC-<NHÓM>-NNN` | `TC-P2P-001` |
| Cross-cutting | `CC-<CHỦ ĐỀ>` | `CC-MONEY` |
| ADR | `ADR-NNNN` | `ADR-0001` |

ID không bao giờ đổi hay dùng lại; mục bị bỏ thì đánh dấu `DEPRECATED`/`REMOVED` thay vì xoá.

## Stack (đã chốt)

- Backend: Java 21 LTS, Spring Boot, Gradle (Kotlin DSL), monorepo có `platform` starter dùng chung.
- Data: PostgreSQL (mỗi service một DB), Kafka + Schema Registry, Redis.
- Frontend: Next.js (App Router, TypeScript), Tailwind + shadcn/ui; `web` và `cms` là BFF gọi qua gateway.
- Hạ tầng: Kubernetes + service mesh (mTLS), cloud. Câu hỏi còn mở: dữ liệu có bắt buộc đặt tại Việt Nam không.

## Lệnh

Chạy trong `source-code/`. Máy chỉ có JDK 8 thì build bằng container (lệnh đầy đủ ở `source-code/README.md`).

- Build + test: `./gradlew build` (cần JDK 21), hoặc từ gốc repo trong Git Bash: `bash source-code/scripts/gradle.sh build` (container JDK 21, cách agent dùng). Test tích hợp dùng Testcontainers nên cần Docker.
- Hạ tầng local: `docker compose up -d --wait` (Postgres, Kafka, Schema Registry, Redis).
- Lint hợp đồng OpenAPI: `docker run --rm -v "${PWD}/contracts:/spec" -w /spec redocly/cli:latest lint openapi/<service>/public.yaml`.
- Mạng công ty có thể chặn tải Gradle qua wrapper (GitHub bị chèn chứng chỉ TLS): dùng Gradle cài sẵn hoặc container `gradle:8.14-jdk21`. Không tắt kiểm tra chứng chỉ để vượt qua.

## Cách làm việc

- **Ghi nhật ký:** xong mỗi phần việc thì thêm một mục vào đầu `docs/worklog.md` (làm gì, kết quả kiểm chứng thật, quyết định, việc còn dở) trước khi báo hoặc commit.
- **Git flow (ADR-0002):** không commit trên `main`. Mỗi phần việc một nhánh `<feat|fix|docs|chore|test>/<ID>-<slug>`, commit theo Conventional Commits (tóm tắt tiếng Việt); qua build, test, review thì tự merge `--no-ff` vào `main` và push `origin` (uỷ quyền của chủ dự án, 2026-11-10). Phần bị chặn thì push nhánh, không merge. Cấm force push, `reset --hard`, đổi remote.
- Báo kết quả trung thực: chưa chạy được build/test/kiểm cú pháp thì nói rõ là chưa kiểm.
- Sửa tài liệu: tăng phiên bản và ghi lịch sử thay đổi trong tài liệu đó.
- Câu hỏi mở mới: ghi trong tài liệu đang viết **và** thêm vào `docs/open-questions.md` (ID `OQ-` tiếp theo). Câu hỏi được trả lời: cập nhật ở đó, rồi cập nhật tài liệu nguồn và gỡ trạng thái `BLOCKED` của test case liên quan.
- Thay đổi kiến trúc hoặc lật lại quyết định đã chốt → viết ADR mới.
