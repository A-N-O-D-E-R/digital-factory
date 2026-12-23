import { useState } from "react";
import type { Approval } from "../api/client";
import { api } from "../api/client";
import { useCan, useChange, useDecide, useProjects, useWorkOrder } from "../api/queries";
import { GATE_LABELS } from "../lib/status";
import { Button } from "@/components/ui/button";
import { Textarea } from "@/components/ui/textarea";

/** A pending gate: approve, reject, or send back with instructions; a scope gate asks which repositories. */
export function ApprovalDecision({ approval }: { approval: Approval }) {
  const can = useCan("approval:decide");
  const decide = useDecide();
  const [comment, setComment] = useState("");
  const send = (decision: "APPROVED" | "REJECTED" | "REVISION") =>
    decide.mutate({ workOrderId: approval.workOrderId, approvalId: approval.id, decision, comment: comment || undefined });
  return (
    <div className="flex flex-col gap-2 rounded-lg border p-3">
      <div className="font-medium">Barrière « {GATE_LABELS[approval.gate] ?? approval.gate} » — étape {approval.stepId}</div>
      {can && approval.gate === "scope" && <ScopeChoice approval={approval} />}
      {can && approval.gate !== "scope" && (
        <>
          <Textarea aria-label="Commentaire" value={comment} onChange={(e) => setComment(e.target.value)}
                    placeholder="Commentaire (facultatif ; requis pour une révision)" className="min-h-16" />
          <div className="flex gap-2">
            <Button variant="ghost" disabled={decide.isPending} onClick={() => send("APPROVED")}
                    className="bg-done text-white">Approuver</Button>
            <Button variant="outline" disabled={decide.isPending || !comment.trim()} onClick={() => send("REVISION")}
                    title="Renvoyer avec les consignes du commentaire">Réviser</Button>
            <Button variant="outline" disabled={decide.isPending} onClick={() => send("REJECTED")}
>Rejeter</Button>
          </div>
        </>
      )}
    </div>
  );
}

/** The repositories of the work order's project: those checked are its scope. */
function ScopeChoice({ approval }: { approval: Approval }) {
  const workOrder = useWorkOrder(approval.workOrderId).data?.workOrder;
  const project = useProjects().data?.find((p) => p.key === workOrder?.project);
  const [chosen, setChosen] = useState<string[]>([]);
  const choose = useChange((repositories: string[]) =>
    api.post(`work-orders/${approval.workOrderId}/scope`, { json: { repositories } }), "Périmètre choisi");
  const decide = useDecide();
  if (!project) {
    return <p className="text-muted-foreground">Chargement du projet…</p>;
  }
  return (
    <div className="flex flex-col gap-2">
      <p className="text-muted-foreground">Le classifier n'a pas su dire quels dépôts du projet {project.name} sont concernés.</p>
      <fieldset aria-label="Dépôts du périmètre" className="flex flex-col gap-1">
        {project.repositories.map((m) => (
          <label key={m.repository} className="flex items-center gap-2">
            <input type="checkbox" checked={chosen.includes(m.repository)}
                   onChange={(e) => setChosen((c) => e.target.checked ? [...c, m.repository] : c.filter((r) => r !== m.repository))} />
            <span className="font-mono">{m.repository}</span>
            <span className="text-muted-foreground">{m.tags.join(", ")}</span>
          </label>
        ))}
      </fieldset>
      <div className="flex gap-2">
        <Button disabled={chosen.length === 0 || choose.isPending} onClick={() => choose.mutate(chosen)}>Valider le périmètre</Button>
        <Button variant="outline" disabled={decide.isPending}
                onClick={() => decide.mutate({ workOrderId: approval.workOrderId, approvalId: approval.id, decision: "REJECTED" })}>Rejeter</Button>
      </div>
    </div>
  );
}
