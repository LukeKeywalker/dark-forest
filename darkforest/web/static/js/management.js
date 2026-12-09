const actionBar = document.querySelector("#conversation-actions");
const archiveButton = document.querySelector("#archive-conversations");
const deleteButton = document.querySelector("#delete-conversations");
const managementStatus = document.querySelector("#management-status");
const deleteDialog = document.querySelector("#delete-dialog");
let busy = false;
let confirming = [];

function counted(count, noun) {
  return count + " " + noun + (count === 1 ? "" : "s");
}
function selectionTargets() {
  const ids = picked.size ? picked : selected ? [selected] : [];
  const targets = new Map();
  let unlinked = 0;
  for (const id of ids) {
    const canvas = nodes.get(id);
    if (eligible(canvas)) targets.set(canvas.conversation, canvas);
    else unlinked++;
  }
  return { targets, unlinked };
}
function syncActions() {
  const { targets, unlinked } = selectionTargets();
  actionBar.hidden = !capabilities.management || !targets.size;
  archiveButton.disabled = deleteButton.disabled = busy || unlinked > 0;
  for (const [button, verb] of [[archiveButton, "Archive"], [deleteButton, "Delete"]]) {
    const label = verb + " " + counted(targets.size, "conversation");
    button.setAttribute("aria-label", label);
    button.title = label;
  }
  document.querySelector("#run-title").textContent = picked.size
    ? picked.size + (picked.size === 1 ? " canvas" : " canvases") + " selected" : "Run details";
  return { targets, unlinked };
}
deleteButton.onclick = () => {
  const { targets, unlinked } = selectionTargets();
  if (!capabilities.management || busy || unlinked || !targets.size) return;
  confirming = [...targets.keys()];
  const quantity = counted(confirming.length, "conversation");
  document.querySelector("#delete-title").textContent = "Delete " + quantity + "?";
  document.querySelector("#confirm-delete").textContent = "Delete " + quantity;
  const list = document.querySelector("#delete-targets");
  list.replaceChildren();
  for (const [id, canvas] of targets) html("li", (canvas.assignment || "Conversation") + " · " + id, list);
  deleteDialog.showModal();
  document.querySelector("#cancel-delete").focus();
};
document.querySelector("#cancel-delete").onclick = () => deleteDialog.close();
deleteDialog.onclose = () => { confirming = []; };
document.querySelector("#confirm-delete").onclick = () => {
  const ids = confirming.slice();
  deleteDialog.close();
  submitAction("delete", ids);
};
archiveButton.onclick = () => {
  const { targets, unlinked } = selectionTargets();
  if (!unlinked) submitAction("archive", [...targets.keys()]);
};
async function submitAction(action, ids) {
  if (!capabilities.management || busy || !ids.length) return;
  busy = true;
  syncActions();
  const deleting = action === "delete";
  managementStatus.textContent = (deleting ? "Deleting " : "Archiving ") + counted(ids.length, "conversation") + "…";
  try {
    const response = await fetch("./manage", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ action, conversations: ids }),
    });
    if (!response.ok) throw new Error();
    const result = await response.json();
    if (!Array.isArray(result.succeeded) || !Array.isArray(result.failed)) throw new Error();
    const completed = new Set(result.succeeded);
    const failed = ids.filter((id) => !completed.has(id));
    const remaining = [...nodes.values()].filter((n) => !completed.has(owner(n)?.conversation));
    if (remaining.length !== nodes.size) update({ nodes: remaining, time: rangeNow(), version });
    const report = [];
    if (completed.size) report.push((deleting ? "Deleted " : "Archived ") + counted(completed.size, "conversation") + ".");
    if (failed.length) report.push("Could not " + action + " " + counted(failed.length, "conversation") + ". Try again.");
    managementStatus.textContent = report.join(" ");
  } catch {
    managementStatus.textContent = "Could not confirm the result. Refresh the dashboard before retrying.";
  } finally {
    busy = false;
    syncActions();
    if (document.activeElement === document.body) viewport.focus({ preventScroll: true });
  }
}

function newConversationId() {
  if (crypto.randomUUID) return crypto.randomUUID();
  // randomUUID requires HTTPS, while getRandomValues also works on HTTP dashboards.
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  bytes[6] = (bytes[6] & 15) | 64;
  bytes[8] = (bytes[8] & 63) | 128;
  const hex = Array.from(bytes, byte => byte.toString(16).padStart(2, "0")).join("");
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join("-");
}

function setupPlantTree() {
  const list = document.querySelector("#plant-workspaces");
  const form = document.querySelector("#plant-create");
  const pathInput = document.querySelector("#plant-path");
  const status = document.querySelector("#plant-status");
  const retry = document.querySelector("#plant-retry");
  const profiles = document.querySelector("#plant-profile");
  const submit = document.querySelector("#plant-submit");
  let busy = false, ready = false;
  function sync() {
    for (const control of [list, profiles, ...form.elements]) control.disabled = busy || !ready;
    submit.disabled = busy || !ready || !list.value || !profiles.value;
  }
  list.onchange = profiles.onchange = sync;
  planner.onclick = () => {
    selectCanvases(new Set());
    panel.hidden = true;
    plantPanel.hidden = false;
    document.querySelector("#run-title").textContent = "Plant new tree";
    showDetails(true);
    runPanel.scrollTop = 0;
    if (!busy && !ready) loadChoices();
    (ready ? list : planner).focus({preventScroll: true});
  };

  async function plant(action, fields = {}) {
    if (!capabilities.plant) throw new Error("Conversation creation is disabled.");
    const response = await fetch("./plant", {
      method: "POST", redirect: "error", headers: {"Content-Type": "application/json"},
      body: JSON.stringify({action, ...fields}),
    });
    if (!response.ok) throw new Error("Canvas returned HTTP " + response.status + ".");
    return response.json();
  }

  submit.onclick = async () => {
    if (submit.disabled) return;
    busy = true;
    sync();
    status.textContent = "Starting conversation…";
    try {
      const id = newConversationId();
      const conversation = await plant("create_conversation", {
        conversation_id: id, workspace: list.value, profile: profiles.value,
      });
      const url = conversationUrl(conversation.id);
      if (!url) throw new Error("Canvas did not return a valid conversation link.");
      status.textContent = "Conversation created. ";
      conversationLink(status, url);
    } catch (error) {
      status.textContent = "Could not open the conversation. " + error.message;
    } finally { busy = false; sync(); }
  };

  function showWorkspaces(items, selectedPath) {
    list.replaceChildren(...items.map(({name, path}) =>
      new Option(name && name !== path ? name + " · " + path : path, path)));
    list.value = selectedPath;
  }

  form.onsubmit = async event => {
    event.preventDefault();
    if (busy || !ready) return;
    const path = pathInput.value.trim();
    busy = true;
    sync();
    status.textContent = "Creating workspace…";
    try {
      const {workspaces} = await plant("create_workspace", {path});
      showWorkspaces(workspaces, path);
      form.reset();
      form.closest("details").open = false;
      status.textContent = "Workspace created.";
    } catch (error) {
      status.textContent = "Could not create workspace. " + error.message;
    } finally { busy = false; sync(); }
  };

  async function loadChoices() {
    busy = true;
    sync();
    retry.hidden = true;
    status.textContent = "Loading workspaces and profiles…";
    try {
      const choices = await plant("choices");
      showWorkspaces(choices.workspaces, choices.active_workspace_path || "");
      profiles.replaceChildren(new Option("Choose a profile…", ""),
        ...choices.profiles.map(({name, id}) => new Option(name, id)));
      profiles.value = choices.active_agent_profile_id || "";
      ready = true;
      status.textContent = choices.profiles.length ? "" : "No agent profiles available.";
    } catch (error) {
      status.textContent = "Could not load choices. " + error.message;
      retry.hidden = false;
    } finally { busy = false; sync(); }
  }
  retry.onclick = loadChoices;
}
