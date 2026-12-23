import { useQuery } from "@tanstack/react-query";
import { createFileRoute } from "@tanstack/react-router";
import { type FormEvent, useState } from "react";
import { api, type Schemas } from "../../api/client";
import { useAdminChange } from "../../api/useAdminChange";
import { Field, formValues } from "../../components/Field";
import { Button } from "@/components/ui/button";
import { NativeSelect } from "@/components/ui/native-select";
import { Table, TableHeader, TableBody, TableRow, TableHead, TableCell } from "@/components/ui/table";

export const Route = createFileRoute("/admin/repositories")({ component: Repositories });

type Repository = Schemas["RepositoryView"];

/** The repositories the factory works on: how to build and test them, in which sandbox image. */
function Repositories() {
  const key = ["repositories"] as const;
  const repositories = useQuery({ queryKey: key, queryFn: () => api.get("repositories").json<Repository[]>() }).data;
  const register = useAdminChange(key, (body: unknown) => api.post("repositories", { json: body }), "Dépôt enregistré");
  const update = useAdminChange(key, (r: Repository) => api.put("repositories", { json: {
    key: r.key, active: !r.active,
    settings: { defaultBranch: r.defaultBranch, testCommand: r.testCommand, testReports: r.testReports, sandboxImage: r.sandboxImage },
  } }), "Dépôt mis à jour");
  const [picked, setPicked] = useState<{ forge: string; path: string }>();
  const submit = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const { forge, path, ...settings } = formValues(e.currentTarget);
    register.mutate({ forge, path, settings }, { onSuccess: () => (e.target as HTMLFormElement).reset() });
  };
  return (
    <section className="flex flex-col gap-4">
      <Available pick={(forge, path) => setPicked({ forge, path })} />
      <form key={picked ? `${picked.forge}:${picked.path}` : "blank"} onSubmit={submit} aria-label="Enregistrer un dépôt"
            className="grid max-w-4xl grid-cols-3 gap-2 rounded-lg border p-3">
        <Field label="Forge"><NativeSelect size="sm" name="forge" defaultValue={picked?.forge}><option>GITHUB</option><option>GITLAB</option></NativeSelect></Field>
        <Field label="Chemin" name="path" required placeholder="acme/api" defaultValue={picked?.path} />
        <Field label="Branche par défaut" name="defaultBranch" required defaultValue="main" />
        <Field label="Commande de test" name="testCommand" required defaultValue="mvn -B verify" />
        <Field label="Rapports JUnit" name="testReports" required defaultValue="**/target/surefire-reports/*.xml" />
        <Field label="Image sandbox" name="sandboxImage" required defaultValue="factory-sandbox" />
        <Button className="col-span-3 w-fit">Enregistrer</Button>
      </form>
      <Table className="w-full max-w-5xl text-left text-xs">
        <TableHeader className="text-muted-foreground">
          <TableRow><TableHead className="py-1">Dépôt</TableHead><TableHead>Branche</TableHead><TableHead>Tests</TableHead><TableHead>Rapports</TableHead><TableHead>Image</TableHead><TableHead /></TableRow>
        </TableHeader>
        <TableBody>
          {repositories?.map((r) => (
            <TableRow key={r.key} className={`border-t ${r.active ? "" : "opacity-60"}`}>
              <TableCell className="py-1.5">{r.key}</TableCell><TableCell>{r.defaultBranch}</TableCell><TableCell className="font-mono">{r.testCommand}</TableCell>
              <TableCell className="font-mono">{r.testReports}</TableCell><TableCell className="font-mono">{r.sandboxImage}</TableCell>
              <TableCell><Button variant="outline" size="sm" onClick={() => update.mutate(r)}>{r.active ? "Désactiver" : "Activer"}</Button></TableCell>
            </TableRow>
          ))}
        </TableBody>
      </Table>
    </section>
  );
}

/** What the forges offer that is not registered yet: picking one fills the form. */
function Available({ pick }: { pick: (forge: string, path: string) => void }) {
  const [open, setOpen] = useState(false);
  const available = useQuery({ queryKey: ["repositories", "available"], enabled: open,
    queryFn: () => api.get("repositories/available").json<Schemas["Available"][]>() });
  if (!open) {
    return <Button variant="outline" className="w-fit" onClick={() => setOpen(true)}>Parcourir les forges</Button>;
  }
  const items = available.data ?? [];
  return (
    <div className="flex max-w-4xl flex-col gap-1 rounded-lg border p-3 text-xs" aria-label="Dépôts des forges">
      {available.isLoading && <span className="text-muted-foreground">Lecture des forges…</span>}
      {items.filter((a) => a.error).map((a) => <span key={a.forge} className="text-failed">{a.forge} : {a.error}</span>)}
      {items.filter((a) => a.path && !a.registered).map((a) => (
        <button key={`${a.forge}:${a.path}`} onClick={() => pick(a.forge, a.path!)}
                className="w-fit rounded px-1 text-left font-mono hover:bg-accent">{a.forge.toLowerCase()}:{a.path}</button>
      ))}
      {!available.isLoading && items.every((a) => !a.path || a.registered) && <span className="text-muted-foreground">Rien de plus à enregistrer.</span>}
    </div>
  );
}
