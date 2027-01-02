import { useCallback, useEffect, useRef, useState } from "react";
import { Link } from "react-router-dom";
import { APIError, notice, useApi } from "./api";
import { labelFor as t, locale } from "./i18n";
import type { inspect, InspectionPoint } from "./survey-viewer";

const fields = {
  name: "Name",
  type: "Property type",
  address: "Address",
  location: "Location",
  floors: "Floors",
  rooms: "Rooms and dimensions",
  bedrooms: "Bedrooms",
  bathrooms: "Bathrooms",
  connections: "Connections",
  amenities: "Amenities",
  exterior: "Exterior",
  notes: "Notes",
};
type Profile = Record<keyof typeof fields, string> & { confirmed: boolean };
type Visit = {
  id: string;
  version: number;
  propertyId: string;
  specialistId: string;
  profile: Profile;
  current?: Profile;
  visit?: string;
  areas: string[];
  instructions: string;
  state: string;
  revision: number;
  stage: number;
  model: string;
  verified: boolean;
  findings: string[];
  suggestions: string[];
  approvals: string[];
  releaseStatus?: string;
  releaseFinding?: string;
  pending: boolean;
  history: { action: string; actor: string; note: string; at: string }[];
  captures: { id: string; area: string }[];
};
type Choice = { name: string; id: string };
type Inbox = { assignments: Visit[]; specialists: Choice[]; properties: Choice[] };
type Viewer = Awaited<ReturnType<typeof inspect>>;

async function digest(bytes: ArrayBuffer) {
  return Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)), (x) =>
    x.toString(16).padStart(2, "0"),
  ).join("");
}

function Model({
  src,
  visit,
  annotate,
  photos,
}: {
  src: string;
  visit: Visit;
  annotate: (part: string) => void;
  photos: string[];
}) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const [viewer, setViewer] = useState<Viewer>();
  const [failed, setFailed] = useState(false);
  const [retry, setRetry] = useState(0);
  const [photo, compare] = useState(-1);
  const [level, setLevel] = useState("");
  const [room, setRoom] = useState("");
  const [cut, setCut] = useState(100);
  const [opacity, setOpacity] = useState(50);
  const [point, mark] = useState<InspectionPoint>({ part: "" });
  useEffect(() => {
    const controller = new AbortController();
    let mounted: Viewer | undefined;
    Promise.all([import("./survey-viewer"), fetch(src, { signal: controller.signal })])
      .then(async ([sdk, response]) => {
        if (!response.ok) throw Error();
        const bytes = await response.arrayBuffer();
        if ((await digest(bytes)) !== visit.model) throw Error();
        if (!canvas.current || controller.signal.aborted) return;
        mounted = await sdk.inspect(canvas.current, bytes, mark);
        if (controller.signal.aborted) mounted.dispose();
        else setViewer(mounted);
      })
      .catch(() => {
        if (!controller.signal.aborted) setFailed(true);
      });
    return () => {
      controller.abort();
      mounted?.dispose();
    };
  }, [src, visit.model, retry]);

  function scope(f: string, r: string) {
    setLevel(f);
    setRoom(r);
    mark({ part: "" });
    compare(-1);
    viewer?.mark("");
    viewer?.filter(f, r);
  }
  function setHeight(value: number) {
    setCut(value);
    viewer?.cut(value / 100);
  }
  const parts = viewer?.parts() ?? [];
  const roomNames = viewer?.rooms(level) ?? [];
  const index = viewer?.photos.indexOf(String(photo + 1)) ?? -1;
  function target(part: string) {
    viewer?.mark(part);
    mark({ part });
  }
  const label =
    point.part + (point.position ? " · " + point.position.map((x) => x.toFixed(2)).join(", ") + " m" : "");
  return (
    <section className="survey-model">
      <h2>{t(visit.verified ? "Verified" : "Draft")} · 3D</h2>
      {failed ? (
        <p className="error" role="alert">
          {t("Unavailable")}{" "}
          <button
            onClick={() => {
              setFailed(false);
              setRetry((n) => n + 1);
            }}
          >
            {t("Retry")}
          </button>
        </p>
      ) : (
        !viewer && <p role="status">{t("Loading 3D view…")}</p>
      )}
      <div className="page-actions">
        {!!viewer?.floors.length && (
          <label>
            {t("Floors")}
            <select value={level} onChange={(e) => scope(e.target.value, "")}>
              <option value="">{t("All")}</option>
              {viewer.floors.map((f) => (
                <option key={f}>{f}</option>
              ))}
            </select>
          </label>
        )}
        {!!roomNames.length && (
          <label>
            {t("Room or location")}
            <select value={room} onChange={(e) => scope(level, e.target.value)}>
              <option value="">{t("All")}</option>
              {roomNames.map((r) => (
                <option key={r}>{r}</option>
              ))}
            </select>
          </label>
        )}
        <label>
          {t("Photo")}
          <select
            disabled={!viewer}
            value={photo}
            onChange={(e) => {
              const i = +e.target.value;
              scope("", "");
              setHeight(100);
              compare(i);
              viewer?.view(viewer.photos.indexOf(String(i + 1)));
            }}
          >
            <option value="-1">3D</option>
            {visit.captures.map((c, i) => (
              <option key={c.id} value={i} disabled={!viewer?.photos.includes(String(i + 1))}>
                {i + 1} · {c.area}
              </option>
            ))}
          </select>
        </label>
      </div>
      <div className="survey-compare" hidden={failed}>
        <canvas aria-label={t("Models")} ref={canvas} />
        {index >= 0 && (
          <img
            key={photo}
            src={photos[photo]}
            alt={visit.captures[photo].area}
            style={{ opacity: opacity / 100 }}
            onLoad={(e) =>
              viewer?.view(index, false, e.currentTarget.naturalWidth / e.currentTarget.naturalHeight)
            }
          />
        )}
      </div>
      <div className="page-actions">
        <button
          className="secondary"
          disabled={!viewer}
          onClick={() => {
            scope("", "");
            setHeight(100);
          }}
        >
          {t("Reset view")}
        </button>
        <button
          className="secondary"
          disabled={!viewer}
          onClick={() => {
            compare(-1);
            setHeight(75);
            viewer?.view(-1, true);
          }}
        >
          {t("Plan")}
        </button>
        <label>
          {t("Cutaway")}
          <input
            type="range"
            disabled={!viewer}
            min="0"
            max="100"
            value={cut}
            onChange={(e) => setHeight(+e.target.value)}
          />
        </label>
        {index >= 0 && (
          <label>
            {t("Photo")} · {opacity}%
            <input type="range" value={opacity} onChange={(e) => setOpacity(+e.target.value)} />
          </label>
        )}
      </div>
      {viewer && (
        <div className="page-actions">
          <label>
            {t("Room or location")} · 3D
            <select value={point.part} onChange={(e) => target(e.target.value)}>
              <option value="">{t("Choose…")}</option>
              {parts.map((part) => (
                <option key={part}>{part}</option>
              ))}
            </select>
          </label>
          <button disabled={!label || visit.state === "cancelled"} onClick={() => annotate(label)}>
            {t("Add note")}
          </button>
        </div>
      )}
      {visit.findings.map((f, i) => {
        const part = f.split(" · ")[0];
        if (!viewer || !parts.includes(part)) return null;
        return (
          <button
            key={i}
            className="secondary"
            onClick={() => {
              target(part);
              setHeight(100);
            }}
          >
            {t("Missing evidence")} · {part}
          </button>
        );
      })}
    </section>
  );
}

export function Onboarding({
  admin,
  combined,
  mode,
}: {
  admin: boolean;
  combined?: boolean;
  mode?: "models" | "chat";
}) {
  const api = useApi();
  const [inbox, setInbox] = useState<Inbox>();
  const [id, choose] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [note, setNote] = useState("");
  const [upload, setUpload] = useState<{ area: string; file: File; key: string }>();
  const [dirty, edit] = useState(false);
  const [newProperty, setNewProperty] = useState(true);
  const [conflict, setConflict] = useState(false);
  const [uploadProgress, progress] = useState(0);
  const [saved, setSaved] = useState(false);
  const comment = useRef<HTMLTextAreaElement>(null);
  const alert = useRef<HTMLParagraphElement>(null);
  const editing = dirty || !!note.trim();
  useEffect(() => {
    if (!editing && !upload) return;
    const leave = (e: BeforeUnloadEvent) => e.preventDefault();
    const link = (e: MouseEvent) => {
      if (e.defaultPrevented || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey || e.button !== 0) return;
      if (!(e.target instanceof Element)) return;
      const anchor = e.target.closest("a");
      if ((anchor && !anchor.target) || e.target.closest("[data-sign-out]")) {
        if (!confirm(t("Discard unsaved edits") + "?")) {
          e.preventDefault();
          e.stopPropagation();
        }
      }
    };
    window.addEventListener("beforeunload", leave);
    document.addEventListener("click", link, true);
    return () => {
      window.removeEventListener("beforeunload", leave);
      document.removeEventListener("click", link, true);
    };
  }, [editing, upload]);
  useEffect(() => {
    if (error) alert.current?.focus();
  }, [error]);

  const visit = inbox?.assignments.find((s) => s.id === id);
  const version = useRef(0);
  const refresh = useCallback(async () => {
    const request = ++version.current;
    try {
      const next = await api<Inbox>("/onboarding");
      if (version.current === request) {
        setInbox(next);
        setConflict(false);
        setError("");
      }
    } catch (e) {
      if (version.current === request) {
        if (e instanceof APIError && [401, 403, 404].includes(e.status)) setInbox(undefined);
        setError(notice(e));
      }
    }
  }, [api]);
  useEffect(() => {
    void refresh();
    return () => {
      version.current++;
    };
  }, [refresh]);
  useEffect(() => {
    if (busy || dirty || conflict || !inbox || upload) return;
    const timer = setInterval(refresh, 10000);
    return () => clearInterval(timer);
  }, [busy, dirty, conflict, upload, inbox, refresh]);
  const path = "/onboarding/" + id;
  async function perform(task: () => Promise<void>) {
    if (busy) return;
    setBusy(true);
    setSaved(false);
    setError("");
    version.current++;
    try {
      await task();
      await refresh();
    } catch (e) {
      if (e instanceof APIError && e.status === 409) setConflict(true);
      setError(notice(e));
    } finally {
      setBusy(false);
    }
  }
  function command(action: string, extra: object = {}) {
    void perform(async () => {
      const saved = await api<Visit>(visit ? path : "/onboarding", {
        method: "POST",
        body: { action, version: visit?.version, ...extra },
      });
      setInbox(
        (prev) =>
          prev && { ...prev, assignments: [saved, ...prev.assignments.filter((v) => v.id !== saved.id)] },
      );
      choose(saved.id);
      if (["message", "return", "request"].includes(action)) setNote("");
      setSaved(action === "save");
      edit(false);
    });
  }
  async function capture(item: NonNullable<typeof upload>) {
    if (item.file.type !== "image/jpeg" || !item.file.size) {
      setError(t("Use a JPEG photograph."));
      return;
    }
    if (item.file.size > 32 * 1024 * 1024) {
      setError(t("Photo exceeds upload limit"));
      return;
    }
    progress(0);
    setUpload(item);
    await perform(async () => {
      const { file, area, key } = item;
      const sha256 = await digest(await file.arrayBuffer());
      const params = new URLSearchParams({ area, sha256, total: String(file.size), mode: "photo" });
      let offset = 0;
      while (offset < file.size) {
        const reply = await api<{ offset: number }>(
          path + "/captures/" + key + "?" + params + "&offset=" + offset,
          { method: "PUT", body: file.slice(offset, offset + 2 ** 20) },
        );
        if (reply.offset <= offset) throw Error("Retry");
        offset = reply.offset;
        progress(Math.round((offset * 100) / file.size));
      }
      setUpload(undefined);
    });
  }
  const editable = visit && !["draft", "accepted", "submitted", "cancelled"].includes(visit.state);
  const photos = visit?.captures.map((c) => api.media("/api/v1" + path + "/captures/" + c.id)) ?? [];
  function change() {
    version.current++;
    edit(true);
    setSaved(false);
  }
  function leave() {
    if ((editing || upload) && !confirm(t("Discard unsaved edits") + "?")) return;
    choose("");
    setNote("");
    edit(false);
    setConflict(false);
    setNewProperty(true);
    setError("");
    setSaved(false);
    setUpload(undefined);
    void refresh();
  }
  const missing = visit?.areas.filter((area) => !visit.captures.some((c) => c.area === area)) ?? [];
  const verified = visit?.state === "verified" && visit.verified && !visit.findings.length && !visit.pending;
  const incomplete =
    visit &&
    Object.keys(fields).filter((key) => {
      if (key === "notes") return false;
      const value = visit.profile[key as keyof typeof fields]?.trim();
      if (!value) return true;
      return (
        ["bedrooms", "bathrooms", "floors"].includes(key) &&
        (!/^\d+$/.test(value) || (key === "floors" && Number(value) === 0))
      );
    });
  const visible =
    inbox?.assignments.filter((s) =>
      mode === "chat"
        ? s.specialistId && s.state !== "cancelled"
        : mode === "models"
          ? s.state !== "draft"
          : true,
    ) ?? [];
  const title =
    mode === "chat" ? "Chat" : mode === "models" ? "Models" : admin ? "Property onboarding" : "My onboarding";
  return (
    <div className="survey">
      <div className="page-actions">
        {id && (
          <button className="secondary" disabled={busy} onClick={leave}>
            {t("Back")}
          </button>
        )}
        <h1>{visit?.profile.name ?? t(title)}</h1>
        <button
          className="secondary"
          disabled={busy || (dirty && !conflict)}
          onClick={() => {
            if (dirty && !confirm(t("Discard unsaved edits") + "?")) return;
            edit(false);
            setSaved(false);
            void refresh();
          }}
        >
          {t("Refresh")}
        </button>
      </div>
      {error && (
        <p role="alert" className="error" tabIndex={-1} ref={alert}>
          {t(error)}
        </p>
      )}
      {inbox && id && id !== "new" && !visit && <p role="alert">{t("Record not found.")}</p>}
      {!inbox && !error && <p role="status">{t("Loading…")}</p>}
      {inbox && !id && (
        <>
          {combined && !mode && (
            <Link to={admin ? "?assigned" : "/workspace/onboarding"}>
              {t(admin ? "My onboarding" : "Property onboarding")}
            </Link>
          )}
          {mode === "chat" && combined && <Link to="/workspace/chat">{t("Messages")}</Link>}
          {admin && !mode && (
            <div className="page-actions">
              <button onClick={() => choose("new")}>{t("Create draft")}</button>
              <Link to="/workspace/invitations">{t("Invitations")}</Link>
            </div>
          )}
          {!visible.length && <p>{t("No assignments")}</p>}
          {visible.map((s) => (
            <button className="secondary survey-row" key={s.id} onClick={() => choose(s.id)}>
              <strong>{s.profile.name}</strong>
              <span>{s.visit && new Date(s.visit).toLocaleString(locale())}</span>
              {mode === "chat" ? (
                <span>
                  {s.history.filter((h) => h.action === "message").at(-1)?.note ?? t("No messages yet.")}
                </span>
              ) : (
                <span>
                  {s.model
                    ? t(s.verified ? "Verified" : "Draft") + " · 3D"
                    : s.captures.length + " " + t("Photos")}
                </span>
              )}
              <span>
                {t(s.state)} · {s.stage}/21
              </span>
            </button>
          ))}
        </>
      )}
      {inbox && admin && !mode && (id === "new" || visit?.state === "draft") && (
        <form
          className="details"
          key={id + (visit?.version ?? "")}
          onChange={change}
          onSubmit={(e) => {
            e.preventDefault();
            const f = new FormData(e.currentTarget);
            const get = (key: string) => String(f.get(key) ?? "");
            command(visit ? "assign" : "create", {
              profile: { name: get("name") },
              propertyId: get("propertyId"),
              specialistId: get("specialistId"),
              visit: get("visit") ? new Date(get("visit")).toISOString() : "",
              areas: get("areas")
                .split("\n")
                .map((s) => s.trim())
                .filter(Boolean),
              instructions: get("instructions"),
            });
          }}
        >
          <fieldset disabled={busy}>
            {!visit && (
              <>
                <label>
                  {t("Property")}
                  <select name="propertyId" onChange={(e) => setNewProperty(!e.target.value)}>
                    <option value="">{t("New property")}</option>
                    {inbox.properties.map((p) => (
                      <option key={p.id} value={p.id}>
                        {p.name}
                      </option>
                    ))}
                  </select>
                </label>
                {newProperty && (
                  <label>
                    {t("Name")}
                    <input name="name" required={newProperty} disabled={!newProperty} />
                  </label>
                )}
              </>
            )}
            <label>
              {t("Specialist")}
              <select name="specialistId" required={!!visit}>
                <option value="">{t("Draft")}</option>
                {inbox.specialists.map((p) => (
                  <option key={p.id} value={p.id}>
                    {p.name}
                  </option>
                ))}
              </select>
            </label>
            <label>
              {t("Visit")}
              <input
                type="datetime-local"
                name="visit"
                defaultValue={visit?.visit && localDate(visit.visit)}
              />
            </label>
            <label>
              {t("Areas")}
              <textarea
                defaultValue={visit?.areas.join("\n")}
                name="areas"
                required
                placeholder={t("Rooms and dimensions") + "\n" + t("Exterior")}
              />
            </label>
            <label>
              {t("Instructions")}
              <textarea name="instructions" defaultValue={visit?.instructions} />
            </label>
            {!inbox.specialists.length && <Link to="/workspace/invitations">{t("Invitations")}</Link>}
            <button disabled={busy}>{t(visit ? "Assign" : "Create")}</button>
          </fieldset>
        </form>
      )}
      {visit && (
        <div key={visit.id}>
          {visit.visit && (
            <p>
              {t("Visit")} · {new Date(visit.visit).toLocaleString(locale())}
            </p>
          )}
          {admin && (
            <p>
              {t("Specialist")} ·{" "}
              {inbox?.specialists.find((s) => s.id === visit.specialistId)?.name ?? t("Unassigned")}
            </p>
          )}
          <p role="status">
            {t(visit.state)} · {t("Stage")} {visit.stage}/21 · {visit.captures.length} {t("Photos")}
          </p>
          {visit.instructions && <p>{visit.instructions}</p>}
          {visit.pending && <p role="status">{t("Pending sync")}</p>}
          {editable && missing.length > 0 && (
            <p>
              {t("Missing evidence")} · {missing.join(", ")}
            </p>
          )}
          {editable && (!visit.profile.confirmed || !!incomplete?.length) && (
            <p>
              {t("Profile")} · {t("Pending confirmation")}{" "}
              {incomplete?.map((key) => t(fields[key as keyof typeof fields])).join(", ")}
            </p>
          )}
          {verified && visit.profile.confirmed && !missing.length && !incomplete?.length && (
            <p>
              {t("Confirm model")} · {t("Finish visit")} (Android)
            </p>
          )}
          {visit.findings.map((f, i) => (
            <p key={i} className="error">
              {f}
            </p>
          ))}
          {mode !== "chat" && visit.state !== "draft" && (
            <>
              {visit.model && (
                <Model
                  key={visit.model}
                  src={api.media("/api/v1" + path + "/model")}
                  visit={visit}
                  annotate={(label) => {
                    setNote((previous) => [previous, label].filter(Boolean).join("\n"));
                    comment.current?.focus();
                  }}
                  photos={photos}
                />
              )}
              <section className="details">
                <h2>{t("Areas")}</h2>
                {visit.areas.map((area) => (
                  <div key={area} className="survey-area" data-missing={missing.includes(area)}>
                    <strong>
                      {area}
                      <small>
                        {missing.includes(area)
                          ? t("Missing evidence")
                          : visit.captures.filter((c) => c.area === area).length + " " + t("Photos")}
                      </small>
                    </strong>
                    {visit.captures
                      .filter((c) => c.area === area)
                      .map((c) => (
                        <a
                          key={c.id}
                          target="_blank"
                          rel="noreferrer"
                          href={photos[visit.captures.indexOf(c)]}
                        >
                          <img loading="lazy" alt={area} src={photos[visit.captures.indexOf(c)]} />
                        </a>
                      ))}
                    {editable && (
                      <label>
                        {t("Photo")}
                        <input
                          type="file"
                          disabled={busy || dirty || !!upload}
                          capture="environment"
                          accept="image/jpeg"
                          onChange={(e) => {
                            const file = e.target.files?.[0];
                            if (file) void capture({ area, file, key: crypto.randomUUID() });
                            e.target.value = "";
                          }}
                        />
                      </label>
                    )}
                  </div>
                ))}
                {upload && (
                  <div className="page-actions" role="status">
                    {upload.area} · {t("Sync")} {uploadProgress}%
                    {!busy && <button onClick={() => capture(upload)}>{t("Retry")}</button>}
                  </div>
                )}
              </section>
              {visit.suggestions.map((s, i) => (
                <p key={i}>{s}</p>
              ))}
              <form
                className="details survey-profile"
                key={visit.version}
                onChange={change}
                onSubmit={(e) => {
                  e.preventDefault();
                  const form = new FormData(e.currentTarget);
                  const areas = String(form.get("areas"))
                    .split("\n")
                    .map((s) => s.trim())
                    .filter(Boolean);
                  form.delete("areas");
                  command("save", {
                    areas,
                    profile: { ...Object.fromEntries(form), confirmed: form.has("confirmed") },
                  });
                }}
              >
                <h2>{t(visit.state === "submitted" ? "Review" : "Profile")}</h2>
                {visit.current && !editable && (
                  <div className="survey-values">
                    <strong>{t("Current")}</strong>
                    <strong>{t("Proposed")}</strong>
                  </div>
                )}
                {Object.entries(fields).map(([key, label]) => {
                  const k = key as keyof typeof fields;
                  return !editable ? (
                    <div className="survey-review" key={k}>
                      <strong>{t(label)}</strong>
                      <div className="survey-values">
                        {visit.current && <span>{visit.current[k] || "—"}</span>}
                        <span>
                          {visit.current && visit.current[k] !== visit.profile[k] ? (
                            <ins>{visit.profile[k] || "—"}</ins>
                          ) : (
                            visit.profile[k] || "—"
                          )}
                        </span>
                      </div>
                    </div>
                  ) : (
                    <label key={k}>
                      {t(label)}
                      {visit.current && visit.current[k] !== visit.profile[k] && (
                        <del>{visit.current[k]}</del>
                      )}
                      <textarea
                        disabled={busy}
                        rows={k === "rooms" ? 4 : 1}
                        name={k}
                        defaultValue={visit.profile[k]}
                      />
                    </label>
                  );
                })}
                {editable && (
                  <>
                    <label>
                      {t("Areas")}
                      <textarea disabled={busy} rows={3} name="areas" defaultValue={visit.areas.join("\n")} />
                    </label>
                    <label>
                      <input
                        disabled={busy}
                        type="checkbox"
                        name="confirmed"
                        defaultChecked={visit.profile.confirmed}
                      />
                      {t("Confirmed")}
                    </label>
                    <button disabled={busy}>{t("Save")}</button>
                    {saved && !dirty && <span role="status"> {t("Saved.")}</span>}
                    {dirty && <span role="status"> {t("· Unsaved changes")}</span>}
                  </>
                )}
              </form>
            </>
          )}
          {visit.specialistId && <h2>{t("Chat")}</h2>}
          {visit.history
            .filter((h) => h.note && h.action !== "approve")
            .map((h, i) => (
              <p key={i}>
                <strong>
                  {h.actor} · {t(h.action)} · {new Date(h.at).toLocaleString(locale())}
                </strong>{" "}
                {h.note}
              </p>
            ))}
          {visit.specialistId && visit.state !== "cancelled" && (
            <>
              <label>
                {t("Message")}
                <textarea
                  ref={comment}
                  disabled={busy}
                  value={note}
                  onChange={(e) => setNote(e.target.value)}
                />
              </label>
              <div className="page-actions">
                <button disabled={busy || !note.trim() || dirty} onClick={() => command("message", { note })}>
                  {t("Send")}
                </button>
                {admin && editable && (
                  <button
                    className="secondary"
                    disabled={busy || !note.trim() || dirty}
                    onClick={() => command("request", { note })}
                  >
                    {t("Request photo")}
                  </button>
                )}
                {admin && !mode && visit.state === "submitted" && (
                  <>
                    <button
                      disabled={busy || !note.trim()}
                      className="secondary"
                      onClick={() => command("return", { note })}
                    >
                      {t("Return")}
                    </button>
                    <button
                      disabled={busy || !!note.trim()}
                      onClick={() => {
                        if (confirm(t("Accept") + " · " + visit.profile.name + "?")) command("accept");
                      }}
                    >
                      {t("Accept")}
                    </button>
                  </>
                )}
              </div>
            </>
          )}
          {admin && !mode && visit.state === "accepted" && (
            <>
              {!visit.propertyId && (
                <button
                  disabled={busy}
                  onClick={() => {
                    if (confirm(t("Activate property") + " · " + visit.profile.name + "?"))
                      command("activate");
                  }}
                >
                  {t("Activate property")}
                </button>
              )}
              <h2>{t("Model release")}</h2>
              <p role="status">
                {t("Stage")} 22 · {t(visit.releaseStatus || "Awaiting approval")}
              </p>
              {visit.releaseFinding && <p className="error">{visit.releaseFinding}</p>}
              {["plan", "cutaway", "walkthrough"].map((note) => (
                <button
                  key={note}
                  disabled={busy || visit.approvals.includes(note)}
                  className="secondary"
                  onClick={() => {
                    if (confirm(t("Approve") + " · " + t(note) + "?")) command("approve", { note });
                  }}
                >
                  {t(visit.approvals.includes(note) ? "Confirmed" : "Approve")} · {t(note)}
                </button>
              ))}
            </>
          )}
          {admin && !mode && !["accepted", "cancelled"].includes(visit.state) && (
            <button
              className="secondary"
              disabled={busy || dirty || !!note.trim()}
              onClick={() => {
                if (confirm(t("Cancel") + " · " + visit.profile.name + "?")) command("cancel");
              }}
            >
              {t("Cancel")}
            </button>
          )}
        </div>
      )}
    </div>
  );
}
function localDate(raw: string) {
  const date = new Date(raw);
  return new Date(date.getTime() - 60000 * date.getTimezoneOffset()).toISOString().slice(0, 16);
}
