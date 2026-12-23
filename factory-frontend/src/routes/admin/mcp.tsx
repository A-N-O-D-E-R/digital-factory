import { useQuery } from "@tanstack/react-query";
import { createFileRoute } from "@tanstack/react-router";
import { format } from "date-fns";
import { type FormEvent, useState } from "react";
import { api, type Schemas } from "../../api/client";
import { useAdminChange } from "../../api/useAdminChange";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";

export const Route = createFileRoute("/admin/mcp")({ component: Mcp });

/** Tokens of MCP clients (OpenCode, Claude Code...) reading the factory at /mcp; a write token may retry work orders. */
function Mcp() {
  const key = ["mcp-tokens"] as const;
  const tokens = useQuery({ queryKey: key, queryFn: () => api.get("mcp-tokens").json<Schemas["Token"][]>() }).data;
  const [jwt, setJwt] = useState<string>();
  const issue = useAdminChange(key, (json: { name: string; write: boolean }) =>
    api.post("mcp-tokens", { json }).json<{ jwt: string }>(), "Jeton émis");
  const revoke = useAdminChange(key, (id: string) => api.delete(`mcp-tokens/${id}`), "Jeton révoqué");
  const submit = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const form = new FormData(e.currentTarget);
    issue.mutate({ name: String(form.get("name")), write: form.get("write") === "on" }, { onSuccess: (r) => setJwt(r.jwt) });
  };
  return (
    <section className="flex max-w-4xl flex-col gap-3">
      <p className="text-muted-foreground">Serveur MCP : <code>{window.location.origin}/mcp</code>, en-tête <code>Authorization: Bearer &lt;jeton&gt;</code>.</p>
      <form onSubmit={submit} className="flex items-center gap-2">
        <Input name="name" required pattern="[a-z0-9][a-z0-9.\-]{0,62}" placeholder="nom-du-client" aria-label="Nom du client" className="w-60" />
        <label className="flex items-center gap-1 text-sm"><input type="checkbox" name="write" /> peut relancer des work orders</label>
        <Button variant="outline">Émettre</Button>
      </form>
      {jwt && (
        <div role="alert" className="flex flex-col gap-1 rounded-lg border border-waiting p-3">
          <span>Jeton MCP, affiché une seule fois :</span>
          <code className="break-all font-mono text-xs">{jwt}</code>
        </div>
      )}
      <ul className="flex flex-col divide-y rounded-lg border text-sm">
        {tokens?.map((t) => (
          <li key={t.id} className="flex items-center gap-3 p-2">
            <span className="font-medium">{t.name}</span>
            <span className="text-muted-foreground">{t.write ? "lecture et relance" : "lecture"} · par {t.createdBy}, {format(new Date(t.createdAt), "d MMM yyyy")}</span>
            {t.active
              ? <Button variant="outline" size="sm" className="ml-auto text-failed" onClick={() => confirm(`Révoquer ${t.name} ?`) && revoke.mutate(t.id)}>Révoquer</Button>
              : <span className="ml-auto text-muted-foreground">révoqué</span>}
          </li>
        ))}
      </ul>
    </section>
  );
}
