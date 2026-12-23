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
      {layer && <LayerEditor key={`${scope}-${layer.updatedAt}`} layer={layer} save={(document, reason) => save.mutate({ document, reason })} />}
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
