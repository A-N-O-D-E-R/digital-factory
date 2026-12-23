import { createFileRoute, Link, useNavigate } from "@tanstack/react-router";
import { format } from "date-fns";
import { fr } from "date-fns/locale";
import { Fragment, useState } from "react";
import { useLiveEvents } from "../api/live";
import { useQuery } from "@tanstack/react-query";
import { api, type Run, type Schemas, type TimelineEvent } from "../api/client";
import { useCan, useCancel, useCurrentUser, useRetry, useRework, useTimeline, useWorkOrder, useWorkOrderAction } from "../api/queries";
import { ApprovalDecision } from "../components/Approvals";
import { AgentStateDot } from "../components/AgentStateDot";
import { Evidence, Plan } from "../components/Evidence";
import { Markdown } from "../components/Markdown";
import { agentState, ENDED, STATUS_LABELS } from "../lib/status";
import { Input } from "@/components/ui/input";
import { Button } from "@/components/ui/button";
import { Textarea } from "@/components/ui/textarea";
import { Table, TableHeader, TableBody, TableRow, TableHead, TableCell } from "@/components/ui/table";

export const Route = createFileRoute("/work-orders/$id")({ component: WorkOrderPage });

const RETRYABLE = ["FAILED", "BLOCKED", "CANCELLED", "CLOSED"];

function WorkOrderPage() {
  const { id } = Route.useParams();
  useLiveEvents(id);
  const detail = useWorkOrder(id);
  const timeline = useTimeline(id);
  if (!detail.data) {
    return <div className="p-6 text-muted-foreground">{detail.isError ? "Work order introuvable." : "Chargement…"}</div>;
  }
  const { workOrder, runs, approvals, costUsd, budgetUsd, budgetRaised, repositories } = detail.data;
  const pending = approvals.filter((a) => a.decision === "PENDING");
  return (
    <div className="flex max-w-5xl flex-col gap-6 p-6">
      <header className="flex flex-col gap-1">
        <div className="flex items-center gap-2">
          <AgentStateDot state={agentState(workOrder.status)} />
          <h1 className="text-lg font-semibold">{workOrder.title}</h1>
        </div>
        <p className="text-muted-foreground">
          {STATUS_LABELS[workOrder.status]}
          {workOrder.currentStep && ` · étape ${workOrder.currentStep} (passage ${workOrder.currentVisit})`}
          {" · "}{workOrder.project ? `projet ${workOrder.project}` : workOrder.repository} · workflow {workOrder.workflow} v{workOrder.workflowVersion}
          {" · "}{formatUsd(costUsd)}{budgetUsd != null && ` sur ${formatUsd(budgetUsd)}${budgetRaised ? " (relevé)" : ""}`}
        </p>
        {workOrder.retryOf && (
          <p className="text-muted-foreground">Nouvelle tentative de{" "}
            <Link to="/work-orders/$id" params={{ id: workOrder.retryOf }} className="underline">{workOrder.retryOf.slice(0, 8)}</Link>
          </p>
        )}
        {(workOrder.outcomeReason || workOrder.pauseReason) && (
          <p className="text-muted-foreground">{workOrder.pauseReason ?? workOrder.outcomeReason}</p>
        )}
        <Actions id={workOrder.id} status={workOrder.status} paused={workOrder.pauseReason?.startsWith("work order paused") ?? false}
                 budgetHeld={workOrder.pauseReason?.includes("budget") ?? false} budgetUsd={budgetUsd ?? null} />
      </header>

      {(repositories ?? []).length > 0 && (
        <section className="flex flex-col gap-2">
          <h2 className="font-medium">Dépôts</h2>
          <ul aria-label="Dépôts du work order" className="flex flex-col divide-y rounded-lg border text-xs">
            {(repositories ?? []).map((r) => (
              <li key={r.repository} className="flex items-center gap-3 p-2">
                <span className="font-mono">{r.repository}</span>
                {r.tags.map((t) => <span key={t} className="rounded border px-1">{t}</span>)}
                <span className="ml-auto text-muted-foreground">
                  {r.prUrl ? <a href={r.prUrl} target="_blank" rel="noreferrer" className="underline">PR #{r.prNumber}</a> : "pas de PR"}
                  {r.checksPassed != null && ` · checks ${r.checksPassed ? "verts" : "rouges"}`}
                  {r.mergedAt && " · fusionnée"}
                </span>
              </li>
            ))}
          </ul>
        </section>
      )}

      {pending.map((approval) => <ApprovalDecision key={approval.id} approval={approval} />)}

      <section className="flex flex-col gap-2">
        <h2 className="font-medium">Demande</h2>
        <Markdown text={workOrder.description} className="text-muted-foreground" />
      </section>

      <Plan workOrderId={workOrder.id} runs={runs} />

      <Evidence workOrderId={workOrder.id} runs={runs} />

      <section className="flex flex-col gap-2">
        <h2 className="font-medium">Runs</h2>
        <RunsTable workOrderId={workOrder.id} runs={runs} />
      </section>

      <section className="flex flex-col gap-2">
        <h2 className="font-medium">Faits</h2>
        <dl className="grid grid-cols-[max-content_1fr] gap-x-4 gap-y-1 font-mono text-xs">
          {Object.entries(workOrder.facts).filter(([, v]) => typeof v !== "object").map(([k, v]) => (
            <div key={k} className="contents"><dt className="text-muted-foreground">{k}</dt><dd>{String(v)}</dd></div>
          ))}
        </dl>
      </section>

      <Path events={timeline.data ?? []} />

      <PrConversation id={workOrder.id} />

      <section className="flex flex-col gap-2">
        <h2 className="font-medium">Chronologie</h2>
        <ol className="flex flex-col gap-1">
          {(timeline.data ?? []).map((event) => <TimelineEntry key={event.id} event={event} />)}
        </ol>
      </section>
    </div>
  );
}

function Actions({ id, status, paused, budgetHeld, budgetUsd }:
  { id: string; status: string; paused: boolean; budgetHeld: boolean; budgetUsd: number | null }) {
  const can = useCan("work-order:write");
  const admin = useCurrentUser().data?.roles.includes("ADMIN") ?? false;
  const cancel = useCancel();
  const rework = useRework();
  const retry = useRetry();
  const action = useWorkOrderAction("Fait");
  const navigate = useNavigate();
  const [instructions, setInstructions] = useState("");
  const [context, setContext] = useState("");
  const [budget, setBudget] = useState("");
  if (!can) {
    return null;
  }
  const active = !ENDED.includes(status);
  return (
    <div className="mt-2 flex flex-col gap-2">
      <div className="flex flex-wrap gap-2">
        {active && (
          <Button variant="outline" onClick={() => confirm("Annuler ce work order ?") && cancel.mutate(id)} disabled={cancel.isPending}
                  className="w-fit">Annuler</Button>
        )}
        {active && (
          <Button variant="outline" onClick={() => action.mutate({ id, action: paused ? "resume" : "pause" })}
                  disabled={action.isPending}>{paused ? "Reprendre" : "Mettre en pause"}</Button>
        )}
        {status === "BLOCKED" && (
          <Button variant="outline" onClick={() => confirm("Reprendre ce travail vous-même ? L'usine n'agira plus, elle suivra sa branche.")
                    && action.mutate({ id, action: "takeover" })}>Reprendre la main</Button>
        )}
        <Button variant="outline" onClick={() => confirm("Réimporter le ticket ? Un nouveau work order est créé.")
                  && action.mutate({ id, action: "reimport" })}>Réimporter le ticket</Button>
      </div>
      {admin && active && budgetHeld && (
        <form className="flex gap-2" onSubmit={(e) => { e.preventDefault(); action.mutate({ id, action: "budget", json: { usd: Number(budget) } }); }}>
          <Input aria-label="Nouveau budget (USD)" type="number" min={0.01} step={0.01} required value={budget}
                 onChange={(e) => setBudget(e.target.value)} placeholder={budgetUsd == null ? "USD" : `plus de ${budgetUsd} USD`} className="w-40" />
          <Button type="submit" variant="outline" disabled={action.isPending}>Relever le budget</Button>
        </form>
      )}
      {RETRYABLE.includes(status) && (
        <form className="flex flex-col gap-2" onSubmit={(e) => {
          e.preventDefault();
          retry.mutate({ id, context: context || undefined },
            { onSuccess: (w) => void navigate({ to: "/work-orders/$id", params: { id: (w as { id: string }).id } }) });
        }}>
          <Textarea aria-label="Recadrage de la nouvelle tentative" value={context} onChange={(e) => setContext(e.target.value)}
                    placeholder="Recadrage pour la nouvelle tentative (facultatif)" className="min-h-16" />
          <Button type="submit" variant="outline" disabled={retry.isPending} className="w-fit">Relancer</Button>
        </form>
      )}
      {status === "BLOCKED" && (
        <form className="flex flex-col gap-2" onSubmit={(e) => { e.preventDefault(); rework.mutate({ id, instructions }); }}>
          <Textarea aria-label="Instructions de reprise" required value={instructions}
                    onChange={(e) => setInstructions(e.target.value)} placeholder="Ce qui manquait pour avancer…"
                    className="min-h-20" />
          <Button type="submit" disabled={rework.isPending}
                  className="w-fit">Reprendre</Button>
        </form>
      )}
    </div>
  );
}

function RunsTable({ workOrderId, runs }: { workOrderId: string; runs: Run[] }) {
  const [open, setOpen] = useState<string>();
  return (
    <Table className="w-full text-left text-xs">
      <TableHeader className="text-muted-foreground">
        <TableRow><TableHead className="py-1">Étape</TableHead><TableHead>Tâche</TableHead><TableHead>Essai</TableHead><TableHead>Statut</TableHead><TableHead>Modèle</TableHead><TableHead>Jetons</TableHead><TableHead>Coût</TableHead><TableHead>Fin</TableHead></TableRow>
      </TableHeader>
      <TableBody>
        {runs.map((run) => (
          <Fragment key={run.id}>
            <TableRow onClick={() => setOpen(open === run.id ? undefined : run.id)} aria-expanded={open === run.id}
                className="cursor-pointer border-t hover:bg-accent">
              <TableCell className="py-1">{run.stepId} #{run.visit}</TableCell><TableCell>{run.task}</TableCell><TableCell>{run.attempt}</TableCell>
              <TableCell className={run.status === "FAILED" || run.status === "INVALID_OUTPUT" ? "text-failed" : ""}>{run.status}</TableCell>
              <TableCell className="font-mono">{run.model ?? "—"}</TableCell>
              <TableCell>{run.inputTokens == null ? "—" : `${formatTokens(run.inputTokens)} → ${formatTokens(run.outputTokens ?? 0)}`}</TableCell>
              <TableCell>{run.costUsd == null ? "—" : formatUsd(run.costUsd)}</TableCell>
              <TableCell>{run.finishedAt ? format(new Date(run.finishedAt), "HH:mm:ss") : "—"}</TableCell>
            </TableRow>
            {open === run.id && <TableRow><TableCell colSpan={8}><RunLogs workOrderId={workOrderId} run={run} /></TableCell></TableRow>}
          </Fragment>
        ))}
      </TableBody>
    </Table>
  );
}

/** Why a run failed and the end of what its sandbox printed (untrusted text, shown as is). */
function RunLogs({ workOrderId, run }: { workOrderId: string; run: Run }) {
  const detail = useQuery({
    queryKey: ["work-orders", workOrderId, "runs", run.id, "logs"],
    queryFn: () => api.get(`work-orders/${workOrderId}/runs/${run.id}`).json<Schemas["RunOutput"]>(),
  }).data;
  return (
    <div className="flex flex-col gap-1 py-2">
      {run.error && <p className="whitespace-pre-wrap text-failed">{run.error}</p>}
      <pre aria-label="Journal du run" className="max-h-80 overflow-auto rounded-md bg-muted p-2 font-mono text-xs">
        {detail ? detail.logs ?? "Pas de journal." : "Chargement…"}
      </pre>
    </div>
  );
}

function TimelineEntry({ event }: { event: TimelineEvent }) {
  const data = event.data as Record<string, unknown>;
  const what = event.type === "pr-event"
    ? `PR : ${data.kind}${data.author ? ` par ${data.author}` : ""}${data.trusted ? "" : ` (ignoré : ${data.ignoredBecause})`}${data.replied ? " — l'usine a répondu" : ""}`
    : event.type === "run" ? `run ${data.task} (${data.step}) : ${data.status}`
    : event.type === "approval" ? `barrière ${data.gate} : ${data.decision}${data.by ? ` par ${data.by}` : ""}`
    : `${data.status}${data.step ? ` · ${data.step}` : ""}${data.reason ? ` — ${data.reason}` : ""}`;
  return (
    <li className="flex gap-3 text-xs">
      <time className="shrink-0 text-muted-foreground">{format(new Date(event.at), "d MMM HH:mm:ss", { locale: fr })}</time>
      <span>{what}</span>
    </li>
  );
}

function formatTokens(value: number): string {
  return value >= 1000 ? `${(value / 1000).toFixed(1)} k` : String(value);
}

function formatUsd(value: number): string {
  return new Intl.NumberFormat("fr-FR", { style: "currency", currency: "USD", maximumFractionDigits: 3 }).format(value);
}

/** The steps the work order went through, in order: why it ended where it did. */
function Path({ events }: { events: TimelineEvent[] }) {
  const visits: string[] = [];
  for (const event of events) {
    const data = event.data as { step?: string; visit?: number };
    const key = data.step ? `${data.step} #${data.visit}` : null;
    if (event.type === "work-order" && key && visits.at(-1) !== key) {
      visits.push(key);
    }
  }
  if (visits.length === 0) {
    return null;
  }
  return (
    <section className="flex flex-col gap-2">
      <h2 className="font-medium">Parcours</h2>
      <ol aria-label="Parcours" className="flex flex-wrap items-center gap-1 text-xs">
        {visits.map((v, i) => (
          <li key={i} className="flex items-center gap-1">
            {i > 0 && <span className="text-muted-foreground">→</span>}
            <span className="rounded-md border px-1.5 py-0.5 font-mono">{v}</span>
          </li>
        ))}
      </ol>
    </section>
  );
}

/** What reviewers and the forge said on the PR, and what the factory did with it (ignored authors too). */
function PrConversation({ id }: { id: string }) {
  const events = useQuery({ queryKey: ["work-orders", id, "pr-events"], queryFn: () => api.get(`work-orders/${id}/pr-events`).json<Schemas["PrEventView"][]>() }).data;
  if (!events?.length) {
    return null;
  }
  return (
    <section className="flex flex-col gap-2">
      <h2 className="font-medium">Conversation de la PR</h2>
      <ol className="flex flex-col gap-1 text-xs">
        {events.map((e) => (
          <li key={e.id} className={`flex flex-col gap-0.5 rounded-md border p-2 ${e.trusted ? "" : "opacity-60"}`}>
            <span>
              <time className="text-muted-foreground">{format(new Date(e.receivedAt), "d MMM HH:mm", { locale: fr })}</time>{" "}
              {e.kind}{e.author && ` · ${e.author}`}
              {!e.trusted && <span className="text-blocked"> · ignoré : {e.ignoredBecause}</span>}
            </span>
            {e.body && <Markdown text={e.body} className="text-muted-foreground" />}
          </li>
        ))}
      </ol>
    </section>
  );
}
