import { fireEvent, screen, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { fakeApi, renderApp, workOrder } from "./test-utils";

const developer = { name: "dev", roles: ["DEVELOPER"], permissions: ["work-order:read", "work-order:write", "approval:decide"] };
const admin = { name: "ada", roles: ["ADMIN"], permissions: ["work-order:read", "work-order:write", "approval:decide", "settings:write"] };
const detail = (over: Record<string, unknown> = {}, rest: Record<string, unknown> = {}) => ({
  workOrder: workOrder(over), costUsd: 0.12, budgetUsd: null, budgetRaised: false, runs: [], approvals: [], repositories: [], ...rest,
});

afterEach(() => vi.unstubAllGlobals());

const confirmAll = () => vi.stubGlobal("confirm", () => true);

describe("work-order actions", () => {
  it("retries a failed work order with context and opens the new one", async () => {
    const calls = fakeApi({
      "GET /api/user": developer, "GET /api/work-orders": [], "GET /api/approvals": [],
      "GET /api/work-orders/wo-1": detail({ status: "FAILED", outcomeReason: "classify failed" }),
      "GET /api/work-orders/wo-1/timeline": [],
      "POST /api/work-orders/wo-1/retry": workOrder({ id: "wo-2" }),
    });
    await renderApp("/work-orders/wo-1");
    fireEvent.change(await screen.findByLabelText("Recadrage de la nouvelle tentative"), { target: { value: "Use the helper" } });
    fireEvent.click(screen.getByRole("button", { name: "Relancer" }));
    await vi.waitFor(() => expect(calls.find((c) => c.what === "POST /api/work-orders/wo-1/retry")?.body)
      .toEqual({ context: "Use the helper" }));
    expect(screen.queryByRole("button", { name: "Mettre en pause" })).not.toBeInTheDocument();
  });

  it("pauses a running work order and takes a blocked one over", async () => {
    confirmAll();
    const calls = fakeApi({
      "GET /api/user": developer, "GET /api/work-orders": [], "GET /api/approvals": [],
      "GET /api/work-orders/wo-1": detail(), "GET /api/work-orders/wo-1/timeline": [],
      "GET /api/work-orders/wo-2": detail({ id: "wo-2", status: "BLOCKED" }), "GET /api/work-orders/wo-2/timeline": [],
    });
    const page = await renderApp("/work-orders/wo-1");
    fireEvent.click(await screen.findByRole("button", { name: "Mettre en pause" }));
    await vi.waitFor(() => expect(calls.some((c) => c.what === "POST /api/work-orders/wo-1/pause")).toBe(true));
    page.unmount();
    await renderApp("/work-orders/wo-2");
    fireEvent.click(await screen.findByRole("button", { name: "Reprendre la main" }));
    await vi.waitFor(() => expect(calls.some((c) => c.what === "POST /api/work-orders/wo-2/takeover")).toBe(true));
  });

  it("sends a plan back with instructions", async () => {
    const gate = { id: "ap-1", workOrderId: "wo-1", stepId: "plan-gate", visit: 1, gate: "plan", decision: "PENDING",
      decidedBy: null, comment: null, createdAt: "2026-10-20T10:01:00Z", decidedAt: null };
    const calls = fakeApi({
      "GET /api/user": developer, "GET /api/work-orders": [], "GET /api/approvals": [gate],
      "GET /api/work-orders/wo-1": detail({ status: "WAITING_FOR_HUMAN" }, { approvals: [gate] }),
      "GET /api/work-orders/wo-1/timeline": [],
    });
    await renderApp("/work-orders/wo-1");
    const revise = await screen.findByRole("button", { name: "Réviser" });
    expect(revise).toBeDisabled(); // a revision says what to change
    fireEvent.change(screen.getByLabelText("Commentaire"), { target: { value: "Split it" } });
    fireEvent.click(revise);
    await vi.waitFor(() => expect(calls.find((c) => c.what === "POST /api/work-orders/wo-1/approvals/ap-1")?.body)
      .toEqual({ decision: "REVISION", comment: "Split it" }));
  });
});

describe("projects", () => {
  const shop = { key: "shop", name: "Shop", description: null, repositories: [
    { repository: "github:acme/api", tags: ["back"] }, { repository: "github:acme/web", tags: ["front"] }] };

  it("asks a person for the scope the classifier could not tell", async () => {
    const gate = { id: "ap-9", workOrderId: "wo-1", stepId: "scope-gate", visit: 1, gate: "scope", decision: "PENDING",
      decidedBy: null, comment: null, createdAt: "2026-10-20T10:01:00Z", decidedAt: null };
    const calls = fakeApi({
      "GET /api/user": developer, "GET /api/work-orders": [], "GET /api/approvals": [gate], "GET /api/projects": [shop],
      "GET /api/work-orders/wo-1": detail({ status: "WAITING_FOR_HUMAN", project: "shop" }, { approvals: [gate] }),
      "GET /api/work-orders/wo-1/timeline": [],
    });
    await renderApp("/work-orders/wo-1");
    const scope = await screen.findByRole("group", { name: "Dépôts du périmètre" });
    fireEvent.click(within(scope).getByRole("checkbox", { name: /acme\/web/ }));
    fireEvent.click(screen.getByRole("button", { name: "Valider le périmètre" }));
    await vi.waitFor(() => expect(calls.find((c) => c.what === "POST /api/work-orders/wo-1/scope")?.body)
      .toEqual({ repositories: ["github:acme/web"] }));
  });

  it("shows each repository's PR of a work order on several", async () => {
    fakeApi({
      "GET /api/user": developer, "GET /api/work-orders": [], "GET /api/approvals": [],
      "GET /api/work-orders/wo-1": detail({ project: "shop" }, { repositories: [
        { repository: "github:acme/api", tags: ["back"], prNumber: 4, prUrl: "https://github.test/acme/api/pull/4", checksPassed: true, mergedAt: null },
        { repository: "github:acme/web", tags: ["front"], prNumber: 9, prUrl: "https://github.test/acme/web/pull/9", checksPassed: null, mergedAt: "2026-10-20T11:00:00Z" }] }),
      "GET /api/work-orders/wo-1/timeline": [],
    });
    await renderApp("/work-orders/wo-1");
    const list = await screen.findByRole("list", { name: "Dépôts du work order" });
    expect(within(list).getByRole("link", { name: "PR #9" })).toHaveAttribute("href", "https://github.test/acme/web/pull/9");
    expect(within(list).getByText(/checks verts/)).toBeInTheDocument();
    expect(screen.getByText(/projet shop/)).toBeInTheDocument();
  });

  it("creates a work order on a project", async () => {
    const calls = fakeApi({
      "GET /api/user": developer, "GET /api/work-orders": [], "GET /api/approvals": [], "GET /api/projects": [shop],
      "GET /api/repositories": [{ key: "github:acme/api", active: true }],
      "POST /api/work-orders": workOrder({ id: "wo-3" }),
    });
    await renderApp("/?action=new-work-order");
    const form = await screen.findByRole("form", { name: "Nouveau work order" });
    fireEvent.click(await within(form).findByRole("radio", { name: /Un projet/ }));
    fireEvent.change(within(form).getByLabelText("Titre"), { target: { value: "Prices" } });
    fireEvent.change(within(form).getByLabelText("Description"), { target: { value: "Show them" } });
    fireEvent.click(within(form).getByRole("button", { name: "Créer" }));
    await vi.waitFor(() => expect(calls.find((c) => c.what === "POST /api/work-orders")?.body)
      .toEqual({ project: "shop", title: "Prices", description: "Show them" }));
  });

  it("lets an admin define a project's tagged repositories", async () => {
    const calls = fakeApi({
      "GET /api/user": admin, "GET /api/work-orders": [], "GET /api/approvals": [], "GET /api/projects": [],
      "GET /api/repositories": [{ key: "github:acme/api", active: true }, { key: "github:acme/web", active: true }],
    });
    await renderApp("/admin/projects");
    const form = await screen.findByRole("form", { name: "Nouveau projet" });
    fireEvent.change(within(form).getByLabelText("Clé"), { target: { value: "shop" } });
    fireEvent.change(within(form).getByLabelText("Nom"), { target: { value: "Shop" } });
    await within(form).findByRole("option", { name: "github:acme/web" });
    fireEvent.change(within(form).getByLabelText("Dépôt 1"), { target: { value: "github:acme/web" } });
    fireEvent.change(within(form).getByLabelText("Étiquettes 1"), { target: { value: "front, ui" } });
    fireEvent.click(within(form).getByRole("button", { name: "Créer le projet" }));
    await vi.waitFor(() => expect(calls.find((c) => c.what === "POST /api/projects")?.body).toEqual({
      key: "shop", name: "Shop", repositories: [{ repository: "github:acme/web", tags: ["front", "ui"] }] }));
  });
});

describe("the factory's infrastructure", () => {
  it("sizes a fleet, retires a worker and switches the Claude credential", async () => {
    const calls = fakeApi({
      "GET /api/user": admin, "GET /api/work-orders": [], "GET /api/approvals": [],
      "GET /api/fleets": [{ name: "local", provider: "docker", elastic: true, autoscale: false, min: 0, max: 3, desired: 1,
        retiring: 0, runsPerInstance: 2, instances: [], error: null }],
      "GET /api/workers": [{ id: "w-1", name: "local-abc123", active: true, draining: false, fleet: "local", retiring: false,
        terminatedAt: null, createdAt: "2026-10-20T10:00:00Z", createdBy: "autoscale" }],
      "GET /api/claude-credential": { configured: true, type: "oauth_token", hint: "sk-ant-oat…", mode: "SUBSCRIPTION",
        credentials: {
          oauth_token: { kind: "oauth_token", hint: "sk-ant-oat…", expiresAt: null, updatedBy: "ada", updatedAt: "2026-10-20T10:00:00Z" },
          api_key: { kind: "api_key", hint: "sk-ant-api…", expiresAt: null, updatedBy: "ada", updatedAt: "2026-10-20T10:00:00Z" } },
        quota: { at: "2026-10-20T10:00:00Z", httpStatus: 200, status: "allowed", error: null,
          windows: [{ name: "five_hour", usedPercent: 42, resetsAt: "2026-10-20T15:00:00Z", status: "allowed" }] } },
    });
    await renderApp("/admin/workers");
    const fleet = await screen.findByLabelText("Flotte local");
    fireEvent.click(within(fleet).getByRole("button", { name: "+" }));
    await vi.waitFor(() => expect(calls.find((c) => c.what === "PUT /api/fleets/local/capacity")?.body).toEqual({ desired: 2 }));
    fireEvent.click(await screen.findByRole("button", { name: "Retirer" }));
    await vi.waitFor(() => expect(calls.some((c) => c.what === "POST /api/workers/w-1/retire")).toBe(true));
    expect(screen.getByLabelText("Fenêtre five_hour")).toHaveTextContent("42 %");
    fireEvent.click(screen.getByRole("button", { name: "Utiliser" }));
    await vi.waitFor(() => expect(calls.find((c) => c.what === "POST /api/claude-credential/billing")?.body)
      .toEqual({ mode: "PAY_PER_USE" }));
  });
});

describe("the work-order list", () => {
  it("filters by status from the URL and by text", async () => {
    fakeApi({
      "GET /api/user": developer, "GET /api/approvals": [],
      "GET /api/work-orders": [workOrder(), workOrder({ id: "wo-2", title: "Add docs", status: "BLOCKED" }),
        workOrder({ id: "wo-3", title: "Fix docs", status: "BLOCKED" })],
    });
    await renderApp("/work-orders?status=BLOCKED");
    const table = await screen.findByRole("table");
    expect(await within(table).findByText("Add docs")).toBeInTheDocument();
    expect(within(table).queryByText("Fix rounding")).not.toBeInTheDocument();
    fireEvent.change(screen.getByLabelText("Rechercher"), { target: { value: "fix" } });
    await vi.waitFor(() => expect(within(screen.getByRole("table")).queryByText("Add docs")).not.toBeInTheDocument());
    expect(within(screen.getByRole("table")).getByText("Fix docs")).toBeInTheDocument();
  });
});

describe("settings as a form", () => {
  it("sets a role's model and skills in the layer, the rest left as it was", async () => {
    const calls = fakeApi({
      "GET /api/user": admin, "GET /api/work-orders": [], "GET /api/approvals": [], "GET /api/repositories": [], "GET /api/projects": [],
      "GET /api/settings": { scope: "global", document: { workflows: { BUG: "bugfix" } }, updatedBy: null, updatedAt: null,
        effective: { models: { opus: "claude-opus-5-5", haiku: "claude-haiku-5-5" },
          roles: { default: { model: "opus", maxTurns: 60, effort: "high" }, classifier: { model: "haiku" } }, risk: { highAboveFiles: 20 } } },
      "GET /api/settings/changes": [],
    });
    await renderApp("/admin/settings");
    fireEvent.change(await screen.findByLabelText("classifier Modèle"), { target: { value: "opus" } });
    fireEvent.change(screen.getByLabelText("classifier Skills (source:skill, …)"), { target: { value: "team:review" } });
    fireEvent.change(screen.getByLabelText("Raison"), { target: { value: "better classes" } });
    fireEvent.click(screen.getByRole("button", { name: "Enregistrer" }));
    await vi.waitFor(() => expect(calls.find((c) => c.what === "PUT /api/settings")?.body).toEqual({
      document: { workflows: { BUG: "bugfix" }, roles: { classifier: { model: "opus", skills: ["team:review"] } } },
      reason: "better classes" }));
  });
});
