import { useQuery } from "@tanstack/react-query";
import { createFileRoute } from "@tanstack/react-router";
import { format } from "date-fns";
import type { FormEvent } from "react";
import { api, type Schemas } from "../../api/client";
import { useAdminChange } from "../../api/useAdminChange";
import { Field, formValues } from "../../components/Field";
import { Button } from "@/components/ui/button";

export const Route = createFileRoute("/admin/skills")({ component: Skills });

/**
 * Skill sources: git repositories read as Claude skill marketplaces. A role picks skills in Paramètres
 * (roles.<rôle>.skills: "source:skill"); its runs get them.
 */
function Skills() {
  const key = ["skill-sources"] as const;
  const sources = useQuery({ queryKey: key, queryFn: () => api.get("skill-sources").json<Schemas["Source"][]>() }).data;
  const add = useAdminChange(key, (json: Record<string, string | undefined>) => api.post("skill-sources", { json }), "Source ajoutée");
  const refresh = useAdminChange(key, (name: string) => api.post(`skill-sources/${name}/refresh`), "Source relue");
  const remove = useAdminChange(key, (name: string) => api.delete(`skill-sources/${name}`), "Source retirée");
  const submit = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const form = e.currentTarget;
    const v = formValues(form);
    const json = v.source?.startsWith("https://") || v.source?.match(/^[\w.-]+\/[\w.-]+$/)
      ? { url: v.source, name: v.name, branch: v.branch } : { repository: v.source, name: v.name, branch: v.branch };
    add.mutate(json, { onSuccess: () => form.reset() });
  };
  return (
    <section className="flex max-w-4xl flex-col gap-4">
      <form onSubmit={submit} aria-label="Nouvelle source de skills" className="grid grid-cols-4 items-end gap-2 rounded-lg border p-3">
        <Field label="URL git, owner/repo ou dépôt enregistré" name="source" required placeholder="https://github.com/acme/skills" />
        <Field label="Nom (facultatif)" name="name" pattern="[a-z0-9][a-z0-9\-]{0,63}" />
        <Field label="Branche (facultatif)" name="branch" placeholder="main" />
        <Button disabled={add.isPending} className="w-fit">Ajouter</Button>
      </form>
      <ul className="flex flex-col divide-y rounded-lg border text-sm">
        {sources?.map((s) => (
          <li key={s.name} className="flex flex-col gap-1 p-3">
            <div className="flex items-center gap-2">
              <span className="font-medium">{s.name}</span>
              <span className="font-mono text-xs text-muted-foreground">{s.url ?? s.repository} @ {s.branch}</span>
              {s.readAt && <span className="text-xs text-muted-foreground">lue {format(new Date(s.readAt), "d MMM HH:mm")}</span>}
              <Button variant="outline" size="sm" className="ml-auto" onClick={() => refresh.mutate(s.name)}>Relire</Button>
              <Button variant="outline" size="sm" className="text-failed"
                      onClick={() => confirm(`Retirer ${s.name} ? Les rôles qui citent ses skills les perdent.`) && remove.mutate(s.name)}>Retirer</Button>
            </div>
            {s.error && <p className="text-xs text-failed">{s.error}</p>}
            <ul className="flex flex-col gap-0.5 text-xs">
              {s.skills.map((k) => (
                <li key={k.name}><code>{s.name}:{k.name}</code> <span className="text-muted-foreground">{k.description}</span></li>
              ))}
            </ul>
          </li>
        ))}
        {sources?.length === 0 && <li className="p-3 text-muted-foreground">Aucune source</li>}
      </ul>
    </section>
  );
}
