import { useQuery } from "@tanstack/react-query";
import { useNavigate } from "@tanstack/react-router";
import { type FormEvent, useState } from "react";
import { api, type Schemas } from "../api/client";
import { useCan, useChange, useProjects } from "../api/queries";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { NativeSelect } from "@/components/ui/native-select";

/** A ticket (key or URL) becomes a work order, on its own repository unless one is chosen. */
export function ImportTicket({ initiallyOpen = false }: { initiallyOpen?: boolean }) {
  const can = useCan("work-order:write");
  const [open, setOpen] = useState(initiallyOpen);
  const navigate = useNavigate();
  const repositories = useQuery({
    queryKey: ["repositories"],
    queryFn: () => api.get("repositories").json<Schemas["RepositoryView"][]>(),
    enabled: open,
  });
  const projects = useProjects().data;
  const importTicket = useChange(
    (json: { ticket: string; repository?: string; project?: string }) => api.post("tickets/import", { json }).json<Schemas["ImportedView"]>(),
    "Ticket importé",
  );
  if (!can) {
    return null;
  }
  if (!open) {
    return <Button variant="outline" onClick={() => setOpen(true)}>Importer un ticket</Button>;
  }
  const submit = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const form = new FormData(e.currentTarget);
    importTicket.mutate({ ticket: String(form.get("ticket")), ...target(String(form.get("repository"))) }, {
      onSuccess: (imported) => { setOpen(false); void navigate({ to: "/work-orders/$id", params: { id: imported.workOrderId } }); },
    });
  };
  return (
    <form onSubmit={submit} className="flex gap-2">
      <Input name="ticket" required autoFocus aria-label="Ticket" placeholder="OPS-12, github:acme/api#12 ou URL"
             className="w-80" />
      <RepositoryChoice repositories={repositories.data} projects={projects} />
      <Button disabled={importTicket.isPending}>Importer</Button>
      <Button variant="outline" type="button" onClick={() => setOpen(false)}>Annuler</Button>
    </form>
  );
}

/** Issues know their repository; Jira and Notion tickets need one chosen, or a project. */
export function RepositoryChoice({ repositories, projects }:
  { repositories?: Schemas["RepositoryView"][]; projects?: Schemas["ProjectView"][] }) {
  return (
    <NativeSelect size="sm" name="repository" aria-label="Dépôt">
      <option value="">Dépôt du ticket</option>
      {repositories?.filter((r) => r.active).map((r) => <option key={r.key}>{r.key}</option>)}
      {projects?.map((p) => <option key={p.key} value={`project:${p.key}`}>Projet {p.name}</option>)}
    </NativeSelect>
  );
}

/** The chosen target as the API takes it: a repository, a project, or none (the ticket's own). */
export function target(choice: string): { repository?: string; project?: string } {
  return !choice ? {} : choice.startsWith("project:") ? { project: choice.slice("project:".length) } : { repository: choice };
}
