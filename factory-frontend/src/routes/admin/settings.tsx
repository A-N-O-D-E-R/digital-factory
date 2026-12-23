import { useQuery } from "@tanstack/react-query";
import { createFileRoute } from "@tanstack/react-router";
import { format } from "date-fns";
import { useState } from "react";
import { api, type Schemas } from "../../api/client";
import { useAdminChange } from "../../api/useAdminChange";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { NativeSelect } from "@/components/ui/native-select";
import { Textarea } from "@/components/ui/textarea";

export const Route = createFileRoute("/admin/settings")({ component: Settings });

/**
 * The global layer (or a repository's), a JSON Merge Patch over the defaults: edited with a reason,
 * every change recorded and restorable. Work orders keep the settings they were created with.
 */
function Settings() {
  const [scope, setScope] = useState("");
  const [mode, setMode] = useState<"form" | "json">("form");
  const searchParams: Record<string, string> = !scope ? {} : scope.startsWith("project:")
    ? { project: scope.slice("project:".length) } : { repository: scope };
  const key = ["settings", scope] as const;
  const projects = useQuery({ queryKey: ["projects"], queryFn: () => api.get("projects").json<Schemas["ProjectView"][]>() }).data;
  const layer = useQuery({ queryKey: key, queryFn: () => api.get("settings", { searchParams }).json<Schemas["Layer"]>() }).data;
  const changes = useQuery({ queryKey: [...key, "changes"], queryFn: () => api.get("settings/changes", { searchParams }).json<Schemas["ChangeView"][]>() }).data;
  const repositories = useQuery({ queryKey: ["repositories"], queryFn: () => api.get("repositories").json<Schemas["RepositoryView"][]>() }).data;
  const save = useAdminChange(key, (body: { document: unknown; reason: string }) => api.put("settings", { searchParams, json: body }), "Paramètres enregistrés");
  const restore = useAdminChange(key, (id: string) => api.post(`settings/changes/${id}/restore`, { json: { reason: "restauration" } }), "Version restaurée");
  return (
    <section className="flex flex-col gap-4">
      <NativeSelect size="sm" aria-label="Portée" value={scope} onChange={(e) => setScope(e.target.value)} className="w-fit">
        <option value="">Global</option>
        {projects?.map((p) => <option key={p.key} value={`project:${p.key}`}>Projet {p.name}</option>)}
        {repositories?.map((r) => <option key={r.key} value={r.key}>{r.key}</option>)}
      </NativeSelect>
      <div className="flex gap-1" role="tablist" aria-label="Mode d'édition">
        {(["form", "json"] as const).map((m) => (
          <button key={m} role="tab" aria-selected={mode === m} onClick={() => setMode(m)}
                  className={`rounded-md px-3 py-1 ${mode === m ? "bg-accent" : "hover:bg-accent"}`}>{m === "form" ? "Formulaire" : "JSON"}</button>
        ))}
      </div>
      {layer && mode === "form" && <SettingsForm key={`${scope}-${layer.updatedAt}`} layer={layer} save={(document, reason) => save.mutate({ document, reason })} />}
      {layer && mode === "json" && <LayerEditor key={`${scope}-${layer.updatedAt}`} layer={layer} save={(document, reason) => save.mutate({ document, reason })} />}
      <h2 className="font-medium">Historique</h2>
      <ul className="flex flex-col divide-y rounded-lg border text-xs">
        {changes?.map((c) => (
          <li key={c.id} className="flex items-center gap-3 p-2">
            <time className="text-muted-foreground">{format(new Date(c.changedAt), "d MMM HH:mm")}</time>
            <span>{c.changedBy}</span><span className="text-muted-foreground">{c.reason}</span>
            <Button variant="outline" size="sm" onClick={() => restore.mutate(c.id)} className="ml-auto">Restaurer l'état d'avant</Button>
          </li>
        ))}
      </ul>
    </section>
  );
}

function LayerEditor({ layer, save }: { layer: Schemas["Layer"]; save: (document: unknown, reason: string) => void }) {
  const [text, setText] = useState(() => JSON.stringify(layer.document ?? {}, null, 2));
  const [reason, setReason] = useState("");
  const parsed = (() => { try { return JSON.parse(text) as unknown; } catch { return undefined; } })();
  return (
    <div className="grid grid-cols-2 gap-4">
      <div className="flex flex-col gap-2">
        <Textarea aria-label="Couche" value={text} onChange={(e) => setText(e.target.value)} spellCheck={false}
                  className="min-h-80 font-mono text-xs" />
        <div className="flex gap-2">
          <Input aria-label="Raison" value={reason} onChange={(e) => setReason(e.target.value)} placeholder="Raison du changement"
                 className="flex-1" />
          <Button disabled={parsed === undefined || !reason.trim()} onClick={() => save(parsed, reason)}
>Enregistrer</Button>
        </div>
        {parsed === undefined && <p className="text-failed">JSON invalide</p>}
      </div>
      <pre aria-label="Paramètres effectifs" className="overflow-auto rounded-md bg-muted p-2 font-mono text-xs">
        {JSON.stringify(layer.effective, null, 2)}
      </pre>
    </div>
  );
}

type Json = Record<string, unknown>;
const ROLE_FIELDS = [
  { key: "model", label: "Modèle", type: "model" },
  { key: "effort", label: "Effort", type: "effort" },
  { key: "maxTurns", label: "Tours", type: "number" },
  { key: "timeoutMinutes", label: "Délai (min)", type: "number" },
  { key: "budgetUsd", label: "Budget (USD)", type: "number" },
  { key: "maxAttempts", label: "Essais", type: "number" },
  { key: "skills", label: "Skills (source:skill, …)", type: "list" },
] as const;

/**
 * The layer as fields: per role, its model, effort, turns, time, budget, attempts and skills; the risk threshold.
 * An empty field is not set in this layer (the placeholder shows what applies).
 */
function SettingsForm({ layer, save }: { layer: Schemas["Layer"]; save: (document: unknown, reason: string) => void }) {
  const document = (layer.document ?? {}) as Json;
  const effective = layer.effective as Json;
  const [roles, setRoles] = useState<Record<string, Json>>(() => structuredClone((document.roles ?? {}) as Record<string, Json>));
  const [risk, setRisk] = useState<string>(() => String(((document.risk ?? {}) as Json).highAboveFiles ?? ""));
  const [reason, setReason] = useState("");
  const effectiveRoles = (effective.roles ?? {}) as Record<string, Json>;
  const models = Object.keys((effective.models ?? {}) as Json);
  const names = [...new Set(["default", ...Object.keys(effectiveRoles)])];
  const set = (role: string, key: string, value: unknown) => setRoles((r) => {
    const next = { ...r, [role]: { ...r[role] } };
    if (value === "" || value === undefined || (Array.isArray(value) && value.length === 0)) {
      delete next[role][key];
    } else {
      next[role][key] = value;
    }
    if (Object.keys(next[role]).length === 0) {
      delete next[role];
    }
    return next;
  });
  const shown = (role: string, key: string) => {
    const value = roles[role]?.[key];
    return Array.isArray(value) ? value.join(", ") : value == null ? "" : String(value);
  };
  const applied = (role: string, key: string) => {
    const value = effectiveRoles[role]?.[key] ?? effectiveRoles.default?.[key];
    return Array.isArray(value) ? value.join(", ") : value == null ? "" : String(value);
  };
  const submit = () => {
    const next: Json = { ...document, roles: Object.keys(roles).length ? roles : undefined };
    const threshold = Number(risk);
    next.risk = risk ? { ...(document.risk as Json), highAboveFiles: threshold } : undefined;
    save(JSON.parse(JSON.stringify(next)), reason);
  };
  return (
    <div className="flex flex-col gap-3">
      <table className="w-full text-left text-xs" aria-label="Rôles">
        <thead className="text-muted-foreground"><tr><th className="py-1">Rôle</th>{ROLE_FIELDS.map((f) => <th key={f.key}>{f.label}</th>)}</tr></thead>
        <tbody>
          {names.map((role) => (
            <tr key={role} className="border-t">
              <td className="py-1 font-mono">{role}</td>
              {ROLE_FIELDS.map((f) => (
                <td key={f.key} className="pr-1">
                  {f.type === "model" || f.type === "effort" ? (
                    <select aria-label={`${role} ${f.label}`} value={shown(role, f.key)} onChange={(e) => set(role, f.key, e.target.value)}
                            className="w-full rounded border bg-transparent px-1 py-0.5">
                      <option value="">{applied(role, f.key) ? `(${applied(role, f.key)})` : "—"}</option>
                      {(f.type === "model" ? models : ["low", "medium", "high", "max"]).map((v) => <option key={v}>{v}</option>)}
                    </select>
                  ) : (
                    <input aria-label={`${role} ${f.label}`} value={shown(role, f.key)} placeholder={applied(role, f.key)}
                           type={f.type === "number" ? "number" : "text"} step="any"
                           onChange={(e) => set(role, f.key, f.type === "number" ? (e.target.value === "" ? "" : Number(e.target.value))
                             : e.target.value.split(",").map((s) => s.trim()).filter(Boolean))}
                           className="w-full rounded border bg-transparent px-1 py-0.5" />
                  )}
                </td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
      <label className="flex items-center gap-2 text-xs">Risque élevé au-delà de
        <input aria-label="Fichiers avant risque élevé" type="number" min={1} value={risk} onChange={(e) => setRisk(e.target.value)}
               placeholder={String(((effective.risk ?? {}) as Json).highAboveFiles ?? "")} className="w-20 rounded border bg-transparent px-1 py-0.5" />
        fichiers modifiés</label>
      <div className="flex gap-2">
        <Input aria-label="Raison" value={reason} onChange={(e) => setReason(e.target.value)} placeholder="Raison du changement" className="flex-1" />
        <Button disabled={!reason.trim()} onClick={submit}>Enregistrer</Button>
      </div>
    </div>
  );
}
