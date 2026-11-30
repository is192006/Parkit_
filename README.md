# ParkIt

Parking reservation and management system for one privately managed
facility. UCS553 Enterprise Web Application mini project.

Design documents (Version 2.1, source of truth) are in [docs/](docs/):
`SRS.md`, `BUSINESS_RULES.md`, `DATABASE_DESIGN.md`, `ARCHITECTURE.md`.

## Current status: complete — backend (Phases 1–7B), customer portal (F0–F3) and admin portal (F4–F7)

Implemented:

- **Phase 1 — foundation:** Java 21 / Spring Boot 3.5 / Maven project in [backend/](backend/);
  PostgreSQL (credentials from environment variables only); JPA with `ddl-auto=validate`;
  Flyway migrations; `ParkItException` hierarchy with RFC 7807 ProblemDetail errors;
  `GET /api/health`.
- **Phase 2 — domain:** entities, enums and repositories; injected `Clock`; `PolicyProperties`.
- **Phase 3 — accounts:** session login with CSRF, BCrypt, first admin from environment,
  profile and password change, customer vehicles, admin customer search.
- **Phase 4 — parking management:** admin slots, slot blocks, rates, facility settings,
  public facility info (`GET /api/facility`), transactional audit logging.
- **Phase 5 — booking and allocation:** quote, balanced slot allocation with a 5-minute
  payment hold, hold release, history and details, hold-expiry sweep, admin bookings.
- **Phase 6 — payments and refunds:** simulated idempotent online and counter payments,
  confirmation, customer cancellation (≥ 2 h before start) and admin cancellation with
  refunds, refund retry.
- **Phase 7A — arrival desk:** QR code (owner only, encodes only the reference), reference
  verification, check-in/check-out, overstay assessment and collection, reassignment
  waits, no-show sweep.
- **Phase 7B — reporting:** occupancy and revenue reports, admin dashboard, read-only
  audit log viewer.
- **Phase F0 — frontend preparation:** public GET access to static pages and assets
  (`/`, `/*.html`, `/css/**`, `/js/**`, `/vendor/**`, `/images/**`, `/fonts/**`,
  `/customer/**`, `/admin/**`) with `/api/**` security unchanged; admin read-only views
  `GET /api/admin/bookings/{ref}/payments` and `GET /api/admin/bookings/{ref}/refunds`.

The full endpoint list is in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) §8.

- **Phase F1 — design system and shell:** static frontend in
  `backend/src/main/resources/static/` (Bootstrap 5.3.9, Bootstrap Icons 1.13.2 and Inter,
  all served locally — no CDN); `css/parkit.css` design tokens and components; shared modules
  `js/api.js` (fetch + CSRF + ProblemDetail errors), `js/auth.js` (session and role routing),
  `js/ui.js` (components), `js/format.js` (IST dates, ₹), `js/shell.js` (sidebar, top bar, user
  menu); placeholder portal homes `/customer/index.html`, `/admin/index.html`; and the
  style guide at `/style-guide.html`.
- **Phase F2 — customer accounts:** public landing page `/` (live facility hours and rates),
  `/register.html` (always creates a CUSTOMER, then signs in), `/login.html` (role-based
  routing; `?next=` honoured only inside the user's own portal), sign-out, customer
  dashboard (current hold with countdown, parked-now, upcoming bookings, quick actions),
  `/customer/profile.html` (name/phone, password change) and `/customer/vehicles.html`
  (add, edit, deactivate). Client checks in `js/validation.js` mirror the server rules.
- **Phase F3 — customer booking flow:** `/customer/book.html` (vehicle + IST times → server
  quote → reserve; the server allocates the slot), `/customer/pay.html` (5-minute hold
  countdown from the server's `holdExpiresAt`, simulated approve/decline, retry without
  extending the hold, one payment in flight, idempotency key kept across network retries,
  release hold), `/customer/confirmation.html` (shown only for CONFIRMED; server QR that
  encodes only the reference), `/customer/bookings.html` (status filters, pagination, state
  in the URL) and `/customer/booking.html` (payments, refund status, cancellation up to
  2 hours before the start).

- **Phase F4 — admin management:** `/admin/index.html` operations dashboard (occupancy,
  arrivals, overstays, attention items, net revenue today; manual refresh),
  `/admin/slots.html` (add/edit slots, block/unblock), `/admin/settings.html` (rates,
  facility hours), `/admin/bookings.html` (search by partial reference or plate, status,
  dates, customer; counter booking; failed-refund retry list), `/admin/booking.html`
  (details, counter payment, cancellation with refund, refund retry) and
  `/admin/customers.html` (read-only customers with vehicles and recent bookings). Backend
  additions (read-only): `GET /api/admin/refunds?status=FAILED` and the `customerId`/`q`
  filters of `GET /api/admin/bookings`. QR quiet zone raised to the standard 4 modules.
- **Phase F5 — arrival desk:** `/admin/desk.html` — verify by typed reference, live camera
  QR scan or photo upload (vendored jsQR, decoded in the browser; camera needs HTTPS or
  localhost), then check in (early arrival and reassignment decided by the server),
  reassignment wait with countdown, check out, overstay collection; today's arrivals,
  parked, waits and no-shows. The page never re-implements a rule: it shows `verify`.
- **Phase F6 — reports and audit:** `/admin/reports.html` (occupancy now: CAR/BIKE slot
  states chart with legend, tooltips and table view, overstaying list; revenue for a date
  range with presets: successful booking payments, collected overstay, successful refunds,
  server net revenue; pending/failed payments listed apart as not revenue) and
  `/admin/audit.html` (filters by actor, action, entity and dates kept in the URL, newest
  first, pagination, read-only details rendered as text).
- **Phase F7 — polish:** every page checked at mobile, tablet and desktop widths for
  overflow, accessibility-audit problems, console errors, failed requests and broken local
  links (`AppCrawlUiTest`); stacked mobile tables fixed; tooltips dismissable with Escape;
  scanned QR content restricted to the reference format; heading order fixed; unused
  "coming soon" navigation code removed.
- **Quick wins (frontend only, no API changes):**
  - *Printable receipt* — "Print / save receipt" on `/customer/confirmation.html` prints a
    clean receipt (or PDF) with the booking details, QR code and amount paid.
  - *Add to calendar* — downloads an `.ics` event for a confirmed booking (`js/ics.js`).
  - *CSV export* — admin bookings (all rows matching the filters) and the occupancy and
    revenue tables on reports (`js/download.js`).
  - *Dark mode* — toggle in the top bar, saved in the browser, follows the OS setting
    until chosen (`js/theme.js`).
  - *Slot map* — admin dashboard grid of every slot coloured free / held / parked /
    blocked / inactive, with overstays flagged; parked and held tiles link to the
    booking (`js/slot-map.js`).

## Prerequisites

| Tool | Version | Notes |
|---|---|---|
| JDK | 21 | Set `JAVA_HOME` to a JDK 21 |
| Maven | — | Not needed; use the included wrapper `mvnw` / `mvnw.cmd` |
| PostgreSQL | 16 or newer | Must allow `CREATE EXTENSION btree_gist` |
| Docker | any recent | Only for the integration tests (Testcontainers) |

## 1. Create the database

As a PostgreSQL superuser (e.g. `postgres`), in `psql`:

```sql
CREATE ROLE parkit_app LOGIN PASSWORD 'choose-a-strong-password';
CREATE DATABASE parkit_db OWNER parkit_app;
\c parkit_db
CREATE EXTENSION IF NOT EXISTS btree_gist;   -- needs superuser; V1 then finds it present
```

## 2. Configure environment variables

The application reads its configuration from environment variables
(see [backend/.env.example](backend/.env.example)). No credentials are stored in source control.

| Variable | Required | Default |
|---|---|---|
| `PARKIT_DB_URL` | no | `jdbc:postgresql://localhost:5432/parkit_db` |
| `PARKIT_DB_USERNAME` | **yes** | — |
| `PARKIT_DB_PASSWORD` | **yes** | — |
| `PARKIT_SERVER_PORT` | no | `8080` |
| `PARKIT_DB_POOL_SIZE` | no | `10` |
| `PARKIT_ADMIN_EMAIL` | first start | — |
| `PARKIT_ADMIN_PASSWORD` | first start | — (min 8 characters, max 72 bytes) |
| `PARKIT_ADMIN_PHONE` | first start | — |
| `PARKIT_ADMIN_NAME` | no | `Administrator` |

The first ADMIN account is created at start-up from the `PARKIT_ADMIN_*` variables
only if no ADMIN exists yet; an existing account is never promoted. Afterwards
the variables may be removed.

PowerShell:

```powershell
$env:PARKIT_DB_USERNAME = "parkit_app"
$env:PARKIT_DB_PASSWORD = "your-password"
```

Bash:

```bash
export PARKIT_DB_USERNAME=parkit_app
export PARKIT_DB_PASSWORD=your-password
```

## 3. Build and test

```bash
cd backend
./mvnw clean verify    # unit + integration tests     (Windows: mvnw.cmd clean verify)
./mvnw verify -Pui     # browser UI tests only (Edge)  (Windows: mvnw.cmd verify -Pui)
```

Both commands need Docker running (disposable Testcontainers PostgreSQL); neither touches
`parkit_db`.

- Unit and web-layer tests always run.
- All integration tests (`*IntegrationTest`) start a disposable PostgreSQL 16 container
  (Testcontainers) and apply the real Flyway migrations to it; they never touch
  `parkit_db`. They are **skipped automatically if Docker is not running**, and the
  build still reports success, so start Docker first and check that the summary shows
  `Skipped: 0`.
- Browser UI tests (Playwright for Java, JUnit tag `ui`) are excluded by default. Run them
  with `./mvnw verify -Pui`; they drive the locally installed Microsoft Edge against the
  app on a random port and a disposable database, and save screenshots to
  `target/ui-screenshots/`. They are skipped, not failed, when Docker is down — check
  `Skipped: 0` here too.

## 4. Run the application

```bash
cd backend
./mvnw spring-boot:run   # Windows: mvnw.cmd spring-boot:run
```

On start-up Flyway applies any pending migrations to `parkit_db`, then
Hibernate validates the mappings.

Check health:

```bash
curl http://localhost:8080/api/health
```

```json
{"status":"UP","database":"UP","schemaVersion":"4","timestamp":"2026-11-15T17:10:00Z"}
```

The endpoint returns HTTP 503 with `"status":"DOWN"` if the database is unreachable.

## Error format

All errors are RFC 7807 `application/problem+json` with a stable `errorCode`:

```json
{"type":"about:blank","title":"Bad Request","status":400,
 "detail":"One or more fields are invalid.","errorCode":"VALIDATION_FAILED",
 "fieldErrors":{"email":"must be a well-formed email address"}}
```

## Project layout

```text
backend/
├── pom.xml, mvnw, mvnw.cmd, .mvn/
└── src/
    ├── main/java/com/parkit/
    │   ├── ParkItApplication.java
    │   ├── config/  controller/  controller/admin/  dto/request/  dto/response/
    │   ├── domain/entity/  domain/enums/  domain/policy/
    │   ├── service/  gateway/  repository/  scheduler/  security/
    │   └── exception/
    ├── main/resources/
    │   ├── application.yml
    │   ├── db/migration/   V1__extensions.sql … V4__booking_wait_resolution.sql
    │   └── static/         frontend: index/login/register.html, customer/*.html,
    │                       admin/*.html (dashboard, desk, bookings, slots, customers, settings),
    │                       css/, js/ (shared modules + js/pages/), vendor/ (Bootstrap, Bootstrap
    │                       Icons, Inter, jsQR 1.4.0 Apache-2.0 for desk QR scanning; all local)
    ├── test/java/com/parkit/
    └── test/resources/static/   test-only fixtures for static-access tests
docs/       design documents
```
