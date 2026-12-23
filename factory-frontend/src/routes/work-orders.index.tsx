import { createFileRoute, Link } from "@tanstack/react-router";
import { formatDistanceToNow } from "date-fns";
import { fr } from "date-fns/locale";
import { useWorkOrders } from "../api/queries";
import { AgentStateDot } from "../components/AgentStateDot";
import { agentState, STATUS_LABELS } from "../lib/status";
import { Input } from "@/components/ui/input";
import { NativeSelect } from "@/components/ui/native-select";
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from "@/components/ui/table";

type ListSearch = { q?: string; status?: string; where?: string; page?: number };

export const Route = createFileRoute("/work-orders/")({
  component: WorkOrderList,
  validateSearch: (s: Record<string, unknown>): ListSearch => ({
    q: typeof s.q === "string" && s.q ? s.q : undefined,
    status: typeof s.status === "string" && s.status ? s.status : undefined,
    where: typeof s.where === "string" && s.where ? s.where : undefined,
    page: typeof s.page === "number" && s.page > 1 ? s.page : undefined,
  }),
});

const PAGE = 25;

/** Every work order, filtered by status, repository or project and text; the filters live in the URL. */
function WorkOrderList() {
  const all = useWorkOrders().data ?? [];
  const search = Route.useSearch();
  const navigate = Route.useNavigate();
  const set = (patch: Partial<ListSearch>) => void navigate({ search: (s) => ({ ...s, ...patch, page: undefined }) });
  const text = search.q?.toLowerCase();
  const filtered = all.filter((w) => (!search.status || w.status === search.status)
    && (!search.where || w.repository === search.where || w.project === search.where)
    && (!text || w.title.toLowerCase().includes(text) || w.description.toLowerCase().includes(text) || w.id.startsWith(text)));
  const page = search.page ?? 1;
  const pages = Math.max(1, Math.ceil(filtered.length / PAGE));
  const places = [...new Set(all.flatMap((w) => [w.repository, w.project ?? ""]).filter(Boolean))].sort();
  return (
    <div className="flex flex-col gap-4 p-6">
      <h1 className="text-lg font-semibold">Work orders</h1>
      <div className="flex flex-wrap gap-2">
        <Input aria-label="Rechercher" placeholder="Titre, description ou id" defaultValue={search.q}
               onChange={(e) => set({ q: e.target.value || undefined })} className="w-72" />
        <NativeSelect aria-label="Statut" value={search.status ?? ""} onChange={(e) => set({ status: e.target.value || undefined })}>
          <option value="">Tous les statuts</option>
          {Object.entries(STATUS_LABELS).map(([k, v]) => <option key={k} value={k}>{v}</option>)}
        </NativeSelect>
        <NativeSelect aria-label="Dépôt ou projet" value={search.where ?? ""} onChange={(e) => set({ where: e.target.value || undefined })}>
          <option value="">Tous les dépôts et projets</option>
          {places.map((p) => <option key={p}>{p}</option>)}
        </NativeSelect>
        <span className="self-center text-muted-foreground">{filtered.length} sur {all.length}</span>
      </div>
      <Table className="w-full text-left text-sm">
        <TableHeader className="text-muted-foreground">
          <TableRow><TableHead>Titre</TableHead><TableHead>Statut</TableHead><TableHead>Étape</TableHead><TableHead>Dépôt ou projet</TableHead><TableHead>Mis à jour</TableHead></TableRow>
        </TableHeader>
        <TableBody>
          {filtered.slice((page - 1) * PAGE, page * PAGE).map((w) => (
            <TableRow key={w.id} className="border-t">
              <TableCell>
                <Link to="/work-orders/$id" params={{ id: w.id }} className="flex items-center gap-2 hover:underline">
                  <AgentStateDot state={agentState(w.status)} /> {w.title}
                </Link>
              </TableCell>
              <TableCell>{STATUS_LABELS[w.status]}</TableCell>
              <TableCell className="font-mono text-xs">{w.currentStep ?? "—"}</TableCell>
              <TableCell className="font-mono text-xs">{w.project ?? w.repository}</TableCell>
              <TableCell className="text-muted-foreground">{formatDistanceToNow(new Date(w.updatedAt), { addSuffix: true, locale: fr })}</TableCell>
            </TableRow>
          ))}
        </TableBody>
      </Table>
      {pages > 1 && (
        <nav aria-label="Pages" className="flex items-center gap-2">
          <button disabled={page === 1} onClick={() => void navigate({ search: (s) => ({ ...s, page: page - 1 }) })}
                  className="rounded-md border px-2 py-1 disabled:opacity-50">Précédente</button>
          <span>{page} / {pages}</span>
          <button disabled={page === pages} onClick={() => void navigate({ search: (s) => ({ ...s, page: page + 1 }) })}
                  className="rounded-md border px-2 py-1 disabled:opacity-50">Suivante</button>
        </nav>
      )}
    </div>
  );
}
