# Glossaire — Digital Factory

| Terme | Définition |
|---|---|
| Work order | Unité de travail de l'usine, de l'entrée à la PR. Ne pas dire « task » ni « job ». |
| Ticket | Élément d'un outil externe d'où vient un work order : issue GitHub/GitLab, issue Jira, page ou ligne Notion. |
| Project | Ensemble ordonné de dépôts étiquetés (`lib`, `back`, `front`, `transverse`…), avec sa couche de paramètres. Un work order sur un projet travaille sur les dépôts de son scope, tous dans le même contexte. |
| Scope | Les dépôts d'un projet retenus pour un work order : choisis par le classifier (clés ou tags), sinon par un humain au gate `scope`. |
| Intake rule | Requête permanente (label, JQL, filtre de base Notion) qui transforme les nouveaux tickets en work orders. |
| Workflow | Définition versionnée du pipeline : graphe d'étapes, transitions conditionnelles, boucles bornées. Le pipeline classique n'est que le workflow par défaut. |
| Step | Étape d'un workflow : `agent` (un rôle d'agent), `factory` (action intégrée : tests, diff, push, PR, merge…) ou `gate` (décision humaine). Ne pas dire « phase ». |
| Condition | Prédicat d'un ensemble fermé (verdict, tests, risque, type, événement de PR…) qui choisit la transition suivante. Jamais de code libre. |
| Agent role | Type d'agent (classifier, analyst, specifier, implementer, reviewer, feedback-triage ou rôle créé) : prompt, outils, modèle. |
| Skill source / Skill | Dépôt git lu comme une marketplace de skills Claude (tout dossier avec un `SKILL.md`). Un rôle choisit ses skills (`roles.<rôle>.skills` : `<source>:<skill>`), remis à ses runs comme plugins locaux. |
| MCP token | Jeton émis par un admin pour un client MCP (`/mcp`) : lecture de l'usine, et relance de work orders s'il est en écriture. Révocable. |
| Prompt version | Texte d'instructions d'un rôle, numéroté et immuable. |
| Gate | Step où le workflow attend un humain : validation du plan, approbation finale. |
| PR watching | Suivi d'une PR ouverte par l'usine jusqu'à sa fusion ou sa fermeture, avec réaction aux événements de la forge. |
| Feedback iteration | Boucle déclenchée par un retour de PR (revue, commentaire, CI rouge, conflit) : triage → code → preuves → push → réponse. |
| Trusted author | Auteur dont les commentaires de PR peuvent déclencher du travail (droit d'écriture sur le dépôt ou liste blanche). |
| Evidence | Fait établi par l'usine elle-même : diff, résultat des tests, résultat des tests d'acceptation. |
| Blocker | Ticket dont un autre attend (lien Jira « Blocks » ou type choisi par l'intake rule) ; résolu s'il est terminé pour sa source, dans un statut déclaré résolu, ou fusionné par l'usine. |
| Circuit breaker | Seuil d'une intake rule (`maxFailures`) : trop de ses work orders bloqués ou en échec, elle se désactive ; la réactiver acquitte. |
| Epic queue | File d'epics d'une intake rule, livrés dans l'ordre : les tickets de l'epic courant (et ce qui les bloque) d'abord. |
| Takeover | Un humain reprend un work order bloqué (bouton, ou ticket passé à un statut de handover) : `HUMAN_TAKEOVER`, l'usine n'agit plus et suit la branche jusqu'à sa fusion (MERGED) ou sa suppression (CANCELLED). |
| Retry | Nouveau work order refaisant le travail d'un work order échoué, bloqué, annulé ou fermé (`retryOf`), informé de la fin du précédent et d'un recadrage facultatif. Le précédent reste tel quel. À distinguer du rework, qui reprend le même work order bloqué. |
| Pause (d'un work order) | Un work order retenu : ses runs en file attendent, aucun step n'avance ; distinct de la pause de l'usine. |
| Revision | Décision de gate renvoyant le travail avec des consignes (le commentaire) : le workflow repart vers l'étape qui l'a produit. |
| Verdict | Avis d'un agent relecteur : PASS ou REVISE. |
| Settings | Paramètres en couches (défauts → global → dépôt), figés sur chaque work order à sa création. |
| Autonomy policy | Jusqu'où une classe de work order va sans humain : PR brouillon, PR prête, fusion. |
| Budget | Plafond de dépense en USD (par work order, par jour) ; l'atteindre met en pause. |
| Run | Une exécution d'un agent pour un stage d'un work order. |
| Worker / Drain | Hôte qui exécute les runs / ne plus lui donner de travail en laissant finir le sien. |
| Fleet / Fleet provider | Ensemble de workers dimensionné par l'usine, via un provider (`docker`, `static` ; une autre infrastructure implémente `FleetProvider`). Chaque instance lancée a son propre worker enregistré. |
| Retire | Retirer un worker d'une flotte : drainé, puis son instance arrêtée une fois inactif (et son jeton révoqué). |
| Billing mode | Identifiant Claude utilisé par les agents : abonnement (jeton OAuth) ou paiement à l'usage (clé API). Quota de l'abonnement épuisé : bascule sur la clé API jusqu'à sa remise à zéro, ou runs d'agent retenus faute de clé. |
| Notification / Channel | Ce qu'un humain doit savoir ou faire (gate en attente, work order bloqué, quota épuisé…), envoyé aux canaux configurés via un `Notifier` (log, webhook, Teams, Slack). |
| Eval run / Fixture | Lot de work orders sur des dépôts fixtures, passé par le vrai pipeline et jugé par des tests cachés. |
| Candidate | Jeu de paramètres évalué contre les paramètres courants avant d'être promu. |
