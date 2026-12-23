import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { createFileRoute } from "@tanstack/react-router";
import { format, formatDistanceToNow } from "date-fns";
import { fr } from "date-fns/locale";
import { type FormEvent, useState } from "react";
import { toast } from "sonner";
import { api, errorMessage, type Schemas } from "../../api/client";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Table, TableHeader, TableBody, TableRow, TableHead, TableCell } from "@/components/ui/table";
import { useAdminChange } from "../../api/useAdminChange";

export const Route = createFileRoute("/admin/workers")({ component: Workers });

type Worker = Schemas["WorkerView"];

/** The hosts executing runs: what they report, drain to update one without killing its runs. */
function Workers() {
  const client = useQueryClient();
  const workers = useQuery({ queryKey: ["workers"], queryFn: () => api.get("workers").json<Worker[]>() });
  const [token, setToken] = useState<string>();
  const change = useMutation({
    mutationFn: (request: () => Promise<unknown>) => request(),
    onSuccess: () => client.invalidateQueries({ queryKey: ["workers"] }),
    onError: async (error) => toast.error(await errorMessage(error)),
  });
  const register = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const name = String(new FormData(event.currentTarget).get("name"));
    change.mutate(async () => setToken((await api.post("workers", { json: { name } }).json<{ token: string }>()).token));
  };
  return (
    <section className="flex max-w-4xl flex-col gap-3">
      <ClaudeToken />
      <Fleets />
      <form onSubmit={register} className="flex gap-2">
        <Input name="name" required pattern="[a-z0-9][a-z0-9.\-]{0,62}" placeholder="nom-du-worker" aria-label="Nom du worker"
                />
        <Button variant="outline">Enregistrer</Button>
      </form>
      {token && (
        <div role="alert" className="flex flex-col gap-1 rounded-lg border border-waiting p-3">
          <span>Jeton du worker, affiché une seule fois (FACTORY_WORKER_TOKEN) :</span>
          <code className="break-all font-mono text-xs">{token}</code>
        </div>
      )}
      <Table className="w-full text-left text-xs">
        <TableHeader className="text-muted-foreground">
          <TableRow><TableHead className="py-1">Nom</TableHead><TableHead>Flotte</TableHead><TableHead>Version</TableHead><TableHead>Image</TableHead><TableHead>Runs</TableHead><TableHead>Signe de vie</TableHead><TableHead>État</TableHead><TableHead /></TableRow>
        </TableHeader>
        <TableBody>
          {workers.data?.map((w) => (
            <TableRow key={w.id} className="border-t">
              <TableCell className="py-1.5">{w.name}</TableCell>
              <TableCell>{w.fleet ?? "—"}</TableCell>
              <TableCell>{w.version ?? "—"}</TableCell>
              <TableCell className="font-mono">{w.image ?? "—"}</TableCell>
              <TableCell>{w.slots == null ? "—" : `${w.busy}/${w.slots}`}</TableCell>
              <TableCell>{w.lastHeartbeatAt ? formatDistanceToNow(new Date(w.lastHeartbeatAt), { addSuffix: true, locale: fr }) : "jamais"}</TableCell>
              <TableCell>{w.terminatedAt ? "Arrêté" : !w.active ? "Révoqué" : w.retiring ? "En retrait" : w.draining ? "En vidange" : "Actif"}</TableCell>
              <TableCell className="flex justify-end gap-1 py-1">
                {w.active && (
                  <Button variant="outline" size="sm" onClick={() => change.mutate(() => api.post(`workers/${w.id}/${w.draining ? "undrain" : "drain"}`))}
>{w.draining ? "Reprendre" : "Vider"}</Button>
                )}
                {w.active && w.fleet && !w.retiring && (
                  <Button variant="outline" size="sm" onClick={() => change.mutate(() => api.post(`workers/${w.id}/retire`))}
                          title="Vidé, puis son instance arrêtée une fois inactif">Retirer</Button>
                )}
                {w.active && !w.fleet && (
                  <Button variant="outline" size="sm" onClick={() => confirm(`Révoquer ${w.name} ? Son jeton cesse de fonctionner.`)
                            && change.mutate(() => api.delete(`workers/${w.id}`))}
                          className="text-failed">Révoquer</Button>
                )}
              </TableCell>
            </TableRow>
          ))}
        </TableBody>
      </Table>
    </section>
  );
}

type Claude = Schemas["ClaudeCredentialStatus"];

/**
 * The agents' Claude credentials: the subscription's OAuth token (claude setup-token) and a Console API key, never
 * shown back; which one the agents use, and the subscription's quota.
 */
function ClaudeToken() {
  const key = ["claude-credential"] as const;
  const status = useQuery({ queryKey: key, queryFn: () => api.get("claude-credential").json<Claude>() }).data;
  const save = useAdminChange(key, (json: { token: string; expiresAt?: string }) => api.put("claude-credential", { json }), "Jeton Claude enregistré");
  const remove = useAdminChange(key, (kind: string) => api.delete("claude-credential", { searchParams: { kind } }), "Jeton Claude supprimé");
  const billing = useAdminChange(key, (mode: string) => api.post("claude-credential/billing", { json: { mode } }), "Facturation changée");
  const probe = useAdminChange(key, () => api.post("claude-credential/quota"), "Quota relu");
  const submit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const form = event.currentTarget;
    const values = new FormData(form);
    const expires = String(values.get("expiresAt") ?? "");
    save.mutate({ token: String(values.get("token")), expiresAt: expires ? new Date(expires).toISOString() : undefined },
      { onSuccess: () => form.reset() });
  };
  const credentials = status?.credentials ?? {};
  return (
    <div className="flex flex-col gap-2 rounded-lg border p-3">
      <div className="flex items-center gap-2">
        <span className={`size-2 rounded-full ${status?.configured && !status.exhaustedUntil ? "bg-done" : "bg-waiting"}`} />
        <span className="font-medium">Claude des agents</span>
        <span className="text-muted-foreground">
          {!status?.configured ? "Non configuré : les runs d'agent échouent"
            : status.mode === "SUBSCRIPTION" ? "Abonnement (jeton OAuth)" : "Paiement à l'usage (clé API)"}
          {status?.subscriptionResumeAt && ` jusqu'au ${format(new Date(status.subscriptionResumeAt), "d MMM HH:mm")}`}
          {status?.exhaustedUntil && ` · quota épuisé jusqu'au ${format(new Date(status.exhaustedUntil), "d MMM HH:mm")}, runs retenus`}
        </span>
      </div>
      <ul className="flex flex-col gap-1 text-xs">
        {Object.values(credentials).map((c) => (
          <li key={c.kind} className="flex items-center gap-2">
            <span className="w-28">{c.kind === "api_key" ? "Clé API" : "Jeton OAuth"}</span>
            <code>{c.hint}</code>
            <span className="text-muted-foreground">par {c.updatedBy}{c.expiresAt && `, expire le ${format(new Date(c.expiresAt), "d MMM yyyy")}`}</span>
            {status?.mode !== (c.kind === "api_key" ? "PAY_PER_USE" : "SUBSCRIPTION") && (
              <Button variant="outline" size="sm" onClick={() => billing.mutate(c.kind === "api_key" ? "PAY_PER_USE" : "SUBSCRIPTION")}>Utiliser</Button>
            )}
            <Button variant="outline" size="sm" className="ml-auto text-failed"
                    onClick={() => confirm("Supprimer cet identifiant Claude ?") && remove.mutate(c.kind)}>Supprimer</Button>
          </li>
        ))}
      </ul>
      {status?.quota && (
        <div className="flex flex-col gap-1 text-xs">
          <span className="text-muted-foreground">Quota de l'abonnement, lu {format(new Date(status.quota.at), "d MMM HH:mm")}
            {status.quota.error && <span className="text-failed"> : {status.quota.error}</span>}</span>
          {status.quota.windows.map((w) => (
            <div key={w.name} className="flex items-center gap-2" aria-label={`Fenêtre ${w.name}`}>
              <span className="w-32 font-mono">{w.name}</span>
              <div className="h-2 w-48 overflow-hidden rounded bg-muted">
                <div className={`h-full ${Number(w.usedPercent) >= 90 ? "bg-failed" : "bg-done"}`} style={{ width: `${Math.min(100, Number(w.usedPercent ?? 0))}%` }} />
              </div>
              <span>{w.usedPercent ?? "?"} %</span>
              {w.resetsAt && <span className="text-muted-foreground">remise à zéro {format(new Date(w.resetsAt), "d MMM HH:mm")}</span>}
            </div>
          ))}
        </div>
      )}
      {credentials.oauth_token && <Button variant="outline" size="sm" className="w-fit" onClick={() => probe.mutate()}>Lire le quota</Button>}
      <form onSubmit={submit} className="flex gap-2">
        <input name="token" type="password" required autoComplete="off" aria-label="Jeton Claude"
               placeholder="Jeton OAuth (claude setup-token) ou clé API (sk-ant-api…)"
               className="flex-1 rounded-md border bg-transparent px-2 py-1.5" />
        <Input name="expiresAt" type="date" aria-label="Expiration du jeton OAuth" title="Expiration (jeton OAuth : un an après claude setup-token)" className="w-40" />
        <button className="rounded-md border px-3 py-1.5 hover:bg-accent">Enregistrer</button>
      </form>
      <small className="text-muted-foreground">Le dernier identifiant enregistré est utilisé. Quota épuisé : bascule sur la clé API jusqu'à la remise à zéro s'il y en a une, sinon les runs attendent.</small>
    </div>
  );
}

/** The fleets of workers: their size, within their bounds; the factory starts and stops their instances. */
function Fleets() {
  const key = ["fleets"] as const;
  const fleets = useQuery({ queryKey: key, queryFn: () => api.get("fleets").json<Schemas["FleetView"][]>() }).data;
  const scale = useAdminChange(key, ({ fleet, desired }: { fleet: string; desired: number }) =>
    api.put(`fleets/${fleet}/capacity`, { json: { desired } }), "Taille demandée");
  if (!fleets?.length) {
    return null;
  }
  return (
    <div className="flex flex-col gap-2 rounded-lg border p-3">
      <span className="font-medium">Flottes</span>
      {fleets.map((f) => (
        <div key={f.name} className="flex items-center gap-3 text-xs" aria-label={`Flotte ${f.name}`}>
          <span className="w-24 font-mono">{f.name}</span>
          <span className="text-muted-foreground">{f.provider}{f.autoscale && " · autoscale"}</span>
          <span>{f.desired} instance(s){f.retiring > 0 && `, ${f.retiring} en retrait`} · {f.min} à {f.max}</span>
          {f.error && <span className="text-failed">{f.error}</span>}
          {f.elastic && (
            <span className="ml-auto flex gap-1">
              <Button variant="outline" size="sm" disabled={f.desired <= f.min} onClick={() => scale.mutate({ fleet: f.name, desired: f.desired - 1 })}>−</Button>
              <Button variant="outline" size="sm" disabled={f.desired >= f.max} onClick={() => scale.mutate({ fleet: f.name, desired: f.desired + 1 })}>+</Button>
            </span>
          )}
        </div>
      ))}
    </div>
  );
}
