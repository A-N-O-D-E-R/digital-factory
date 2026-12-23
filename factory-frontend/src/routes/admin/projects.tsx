import { useQuery } from "@tanstack/react-query";
import { createFileRoute } from "@tanstack/react-router";
import { type FormEvent, useState } from "react";
import { api, type Schemas } from "../../api/client";
import { useAdminChange } from "../../api/useAdminChange";
import { Field, formValues } from "../../components/Field";
import { Button } from "@/components/ui/button";

export const Route = createFileRoute("/admin/projects")({ component: Projects });

type Project = Schemas["ProjectView"];
type Member = { repository: string; tags: string };

/**
 * Projects: repositories worked on together, each tagged with its part (lib, back, front, transverse: the merge
 * order). Their settings layer is edited in Paramètres.
 */
function Projects() {
  const key = ["projects"] as const;
  const projects = useQuery({ queryKey: key, queryFn: () => api.get("projects").json<Project[]>() }).data;
  const repositories = useQuery({ queryKey: ["repositories"], queryFn: () => api.get("repositories").json<Schemas["RepositoryView"][]>() }).data;
  const save = useAdminChange(key, ({ key: k, existing, ...body }: { key: string; existing: boolean; name: string; description?: string; repositories: unknown[] }) =>
    existing ? api.put(`projects/${k}`, { json: body }) : api.post("projects", { json: { key: k, ...body } }), "Projet enregistré");
  const remove = useAdminChange(key, (k: string) => api.delete(`projects/${k}`), "Projet supprimé");
  const [editing, setEditing] = useState<Project | null>(null);
  return (
    <section className="flex max-w-4xl flex-col gap-4">
      <ProjectForm key={editing?.key ?? "new"} project={editing} repositories={repositories ?? []}
                   save={(body) => save.mutate(body, { onSuccess: () => setEditing(null) })} />
      <ul className="flex flex-col divide-y rounded-lg border text-sm">
        {projects?.map((p) => (
          <li key={p.key} className="flex flex-col gap-1 p-3">
            <div className="flex items-center gap-2">
              <span className="font-medium">{p.name}</span><code className="text-muted-foreground">{p.key}</code>
              <Button variant="outline" size="sm" className="ml-auto" onClick={() => setEditing(p)}>Modifier</Button>
              <Button variant="outline" size="sm" className="text-failed"
                      onClick={() => confirm(`Supprimer le projet ${p.name} ?`) && remove.mutate(p.key)}>Supprimer</Button>
            </div>
            {p.description && <p className="text-muted-foreground">{p.description}</p>}
            <ul className="flex flex-wrap gap-2 text-xs">
              {p.repositories.map((m) => (
                <li key={m.repository} className="rounded border px-1.5 py-0.5"><span className="font-mono">{m.repository}</span>
                  {m.tags.length > 0 && <span className="text-muted-foreground"> · {m.tags.join(", ")}</span>}</li>
              ))}
            </ul>
          </li>
        ))}
        {projects?.length === 0 && <li className="p-3 text-muted-foreground">Aucun projet</li>}
      </ul>
    </section>
  );
}

function ProjectForm({ project, repositories, save }: { project: Project | null; repositories: Schemas["RepositoryView"][];
  save: (body: { key: string; existing: boolean; name: string; description?: string; repositories: unknown[] }) => void }) {
  const [members, setMembers] = useState<Member[]>(() =>
    project?.repositories.map((m) => ({ repository: m.repository, tags: m.tags.join(", ") })) ?? [{ repository: "", tags: "" }]);
  const submit = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const v = formValues(e.currentTarget);
    save({ key: project?.key ?? v.key, existing: project != null, name: v.name, description: v.description,
      repositories: members.filter((m) => m.repository).map((m) => ({ repository: m.repository,
        tags: m.tags.split(",").map((t) => t.trim()).filter(Boolean) })) });
  };
  const set = (i: number, patch: Partial<Member>) => setMembers((ms) => ms.map((m, j) => (j === i ? { ...m, ...patch } : m)));
  return (
    <form onSubmit={submit} aria-label={project ? `Projet ${project.name}` : "Nouveau projet"} className="flex flex-col gap-2 rounded-lg border p-3">
      <div className="grid grid-cols-3 gap-2">
        <Field label="Clé" name="key" required={!project} disabled={project != null} defaultValue={project?.key} pattern="[a-z][a-z0-9\-]{0,62}" />
        <Field label="Nom" name="name" required defaultValue={project?.name} />
        <Field label="Description" name="description" defaultValue={project?.description ?? ""} />
      </div>
      <span className="text-xs">Dépôts, dans l'ordre (étiquettes : lib, back, front, transverse…)</span>
      {members.map((m, i) => (
        <div key={i} className="flex gap-2">
          <select aria-label={`Dépôt ${i + 1}`} value={m.repository} onChange={(e) => set(i, { repository: e.target.value })}
                  className="rounded-md border bg-transparent px-2 py-1 text-sm">
            <option value="">—</option>
            {repositories.filter((r) => r.active).map((r) => <option key={r.key}>{r.key}</option>)}
          </select>
          <input aria-label={`Étiquettes ${i + 1}`} value={m.tags} onChange={(e) => set(i, { tags: e.target.value })}
                 placeholder="back" className="rounded-md border bg-transparent px-2 py-1 text-sm" />
          <Button type="button" variant="outline" size="sm" onClick={() => setMembers((ms) => ms.filter((_, j) => j !== i))}>Retirer</Button>
        </div>
      ))}
      <div className="flex gap-2">
        <Button type="button" variant="outline" size="sm" onClick={() => setMembers((ms) => [...ms, { repository: "", tags: "" }])}>Ajouter un dépôt</Button>
        <Button type="submit" size="sm">{project ? "Enregistrer" : "Créer le projet"}</Button>
      </div>
    </form>
  );
}
