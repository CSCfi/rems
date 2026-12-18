#!/usr/bin/env python3
"""Generate the REMS architecture diagram as SVG."""
import sys

W, H = 1200, 725
FONT = "Helvetica, Arial, sans-serif"
INK = "#1a1a1a"
MUTED = "#555555"
REMS_FILL = "#eef4f9"
REMS_STROKE = "#1f4e79"
COMP_FILL = "#ffffff"
COMP_STROKE = "#1f4e79"
EXT_FILL = "#f4f4f4"
EXT_STROKE = "#666666"
ACCENT = "#1f4e79"

out = []
def add(s): out.append(s)

def esc(t):
    return t.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

def text_block(x, y, lines, size=11, weight="normal", fill=INK, anchor="middle", style="normal", lh=None):
    lh = lh or size * 1.3
    add(f'<text x="{x}" y="{y}" font-family="{FONT}" font-size="{size}" font-weight="{weight}" '
        f'font-style="{style}" fill="{fill}" text-anchor="{anchor}">')
    for i, l in enumerate(lines):
        dy = 0 if i == 0 else lh
        add(f'  <tspan x="{x}" dy="{dy}">{esc(l)}</tspan>')
    add('</text>')

def box(x, y, w, h, title, lines=(), fill=COMP_FILL, stroke=COMP_STROKE, dash=None, rx=4, tsize=12, lsize=10.5):
    d = f' stroke-dasharray="{dash}"' if dash else ""
    add(f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="{rx}" fill="{fill}" stroke="{stroke}" stroke-width="1.2"{d}/>')
    n = 1 + len(lines)
    total = tsize * 1.25 + len(lines) * lsize * 1.3
    ty = y + (h - total) / 2 + tsize * 0.95
    text_block(x + w / 2, ty, [title], size=tsize, weight="bold")
    if lines:
        text_block(x + w / 2, ty + tsize * 0.35 + lsize * 1.3, list(lines), size=lsize, fill=MUTED)

def cylinder(x, y, w, h, title, lines=()):
    ry = 9
    add(f'<path d="M{x},{y+ry} A{w/2},{ry} 0 0 1 {x+w},{y+ry} L{x+w},{y+h-ry} '
        f'A{w/2},{ry} 0 0 1 {x},{y+h-ry} Z" fill="{EXT_FILL}" stroke="{EXT_STROKE}" stroke-width="1.2"/>')
    add(f'<path d="M{x},{y+ry} A{w/2},{ry} 0 0 0 {x+w},{y+ry}" fill="none" stroke="{EXT_STROKE}" stroke-width="1.2"/>')
    total = 12 * 1.25 + len(lines) * 10.5 * 1.3
    ty = y + ry + (h - ry - total) / 2 + 12 * 0.95
    text_block(x + w / 2, ty, [title], size=12, weight="bold")
    text_block(x + w / 2, ty + 12 * 0.35 + 10.5 * 1.3, list(lines), size=10.5, fill=MUTED)

def arrow(points, dashed=False, both=False, color=INK):
    d = "M" + " L".join(f"{px},{py}" for px, py in points)
    da = ' stroke-dasharray="5,3"' if dashed else ""
    ms = ' marker-start="url(#arrS)"' if both else ""
    add(f'<path d="{d}" fill="none" stroke="{color}" stroke-width="1.1"{da}{ms} marker-end="url(#arr)"/>')

def label(x, y, lines, anchor="middle", size=9.5):
    # white halo so labels stay legible over lines
    lh = size * 1.25
    add(f'<text x="{x}" y="{y}" font-family="{FONT}" font-size="{size}" fill="{INK}" text-anchor="{anchor}" '
        f'stroke="#ffffff" stroke-width="3" paint-order="stroke" stroke-linejoin="round">')
    for i, l in enumerate(lines):
        add(f'  <tspan x="{x}" dy="{0 if i == 0 else lh}">{esc(l)}</tspan>')
    add('</text>')

add(f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}">')
add('<title>REMS system architecture</title>')
add('<defs>'
    '<marker id="arr" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">'
    f'<path d="M0,0 L10,5 L0,10 z" fill="{INK}"/></marker>'
    '<marker id="arrS" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">'
    f'<path d="M0,0 L10,5 L0,10 z" fill="{INK}"/></marker>'
    '</defs>')
add(f'<rect width="{W}" height="{H}" fill="#ffffff"/>')

# ---------------- Clients ----------------
box(330, 20, 300, 62, "Web browser",
    ["Users: applicants, handlers, reviewers, deciders,", "owners · REMS single-page app (ClojureScript)"],
    fill=EXT_FILL, stroke=EXT_STROKE)
box(680, 20, 240, 62, "API clients",
    ["Integrations, scripts, data services", "(API key + user id)"],
    fill=EXT_FILL, stroke=EXT_STROKE)

# Reverse proxy (optional)
box(280, 112, 640, 34, "Reverse proxy / load balancer", [], fill=EXT_FILL, stroke=EXT_STROKE, dash="5,3", tsize=11.5)
text_block(912, 133, ["TLS termination (optional)"], size=9.5, fill=MUTED, anchor="end", style="italic")

arrow([(480, 82), (480, 112)], both=True)
label(486, 101, ["HTTPS"], anchor="start")
arrow([(800, 82), (800, 112)], both=True)
label(806, 101, ["HTTPS / REST + JSON"], anchor="start")

# ---------------- REMS server ----------------
RX, RY, RW, RH = 250, 168, 690, 392
add(f'<rect x="{RX}" y="{RY}" width="{RW}" height="{RH}" rx="6" fill="{REMS_FILL}" stroke="{REMS_STROKE}" stroke-width="1.8"/>')
text_block(RX + 12, RY + 18, ["REMS server"], size=13.5, weight="bold", fill=ACCENT, anchor="start")
text_block(RX + 100, RY + 18, ["Clojure on the JVM · embedded Jetty"], size=10, fill=ACCENT, anchor="start", style="italic")

def layer_label(y, t):
    text_block(282, y, [t], size=9.5, fill=ACCENT, anchor="start", style="italic")

# Layer 1: HTTP / API
layer_label(203, "HTTP & API layer")
box(280, 208, 190, 56, "Authentication", ["OIDC client · sessions · API keys", "user-data plugins (transform/validate)"], lsize=9.5)
box(480, 208, 220, 56, "REST API", ["/api/*, OpenAPI (Swagger) schema", "role-based access control"])
box(710, 208, 210, 56, "Web front end", ["SPA bundle, themes, translations,", "extra pages, PDF / CSV export"])

# Layer 2: services
layer_label(283, "Service layer")
box(280, 288, 190, 56, "Entitlements & visas", ["entitlement lifecycle,", "GA4GH visas (/api/permissions)"])
box(480, 288, 220, 56, "Application service", ["commands, permissions,", "invitations, attachments"])
box(710, 288, 210, 56, "Catalogue & administration", ["resources, forms, workflows, licenses,", "organizations, categories"], lsize=9.5)

# Layer 3: domain
layer_label(363, "Domain layer (event-sourced)")
box(280, 368, 400, 56, "Application model",
    ["commands → validated domain events → application state (projection)",
     "events cache · permission model · workflow rules"])
box(710, 368, 210, 56, "Process managers & bots",
    ["approver, rejecter, bona fide,", "expirer / eraser (scheduled)"])

# Layer 4: infrastructure
layer_label(443, "Persistence & integration layer")
box(280, 448, 190, 92, "Data access", ["HugSQL / conman,", "HikariCP pool,", "Migratus schema migrations"])
box(480, 448, 220, 92, "Application search", ["Apache Lucene full-text index", "of application contents,", "rebuilt from the event log"])
box(710, 448, 210, 92, "Outbox & pollers",
    ["persistent outbox in the database;", "delivery retried with back-off:", "e-mail · event notifications"])

# Internal arrows (downward dependencies)
arrow([(590, 264), (590, 288)])
arrow([(510, 264), (510, 276), (410, 276), (410, 288)])
arrow([(710, 236), (700, 236)])
arrow([(680, 264), (680, 276), (760, 276), (760, 288)])
arrow([(590, 344), (590, 368)])
arrow([(450, 344), (450, 368)])
arrow([(815, 344), (815, 368)])
arrow([(682, 396), (708, 396)], both=True)
arrow([(450, 424), (450, 448)])
arrow([(590, 424), (590, 448)])
arrow([(815, 424), (815, 448)])

# Proxy -> server
add(f'<path d="M480,146 L480,156 L815,156" fill="none" stroke="{INK}" stroke-width="1.1"/>')
add(f'<path d="M800,146 L800,156" fill="none" stroke="{INK}" stroke-width="1.1"/>')
arrow([(590, 156), (590, 208)])
arrow([(815, 156), (815, 208)])

# ---------------- Left: identity ----------------
box(20, 190, 190, 90, "Identity provider",
    ["OpenID Connect provider,", "e.g. LS AAI, Haka / eduGAIN", "via an OIDC proxy"],
    fill=EXT_FILL, stroke=EXT_STROKE)
box(20, 300, 190, 72, "GA4GH visa issuers",
    ["trusted issuers' JWKS", "(signature verification)"],
    fill=EXT_FILL, stroke=EXT_STROKE)

# browser <-> IdP login redirect
arrow([(330, 40), (115, 40), (115, 190)], dashed=False)
label(222, 34, ["user login (browser redirect)"])
# REMS auth <-> IdP back-channel
arrow([(280, 236), (210, 236)])
label(245, 208, ["token,", "userinfo,", "revoke"])
# Entitlements -> visa issuers
arrow([(280, 322), (210, 322)])
label(245, 314, ["JWKS"])

# ---------------- Right: outbound integrations ----------------
EX = 990
box(EX, 438, 190, 52, "Mail server", ["SMTP"], fill=EXT_FILL, stroke=EXT_STROKE)
box(EX, 502, 190, 64, "Event subscribers", ["HTTP PUT of application", "events (filterable by type)"], fill=EXT_FILL, stroke=EXT_STROKE)

arrow([(920, 464), (EX, 464)], dashed=True)
arrow([(920, 530), (EX, 530)], dashed=True)

# ---------------- Bottom: storage ----------------
cylinder(280, 600, 300, 110, "PostgreSQL",
         ["event store (application events), catalogue,", "forms, workflows, users, roles, attachments,",
          "API keys, entitlements, outbox, audit log"])
cylinder(630, 600, 290, 110, "Local file system",
         ["Lucene search index,", "plugin code, theme and", "translation overrides"])

arrow([(375, 540), (375, 600)], both=True)
label(381, 574, ["JDBC"], anchor="start")
arrow([(590, 540), (590, 576), (700, 576), (700, 600)], both=True)
label(645, 571, ["index read / write"])

# ---------------- Legend ----------------
lx, ly = 20, 600
add(f'<rect x="{lx}" y="{ly}" width="230" height="110" rx="4" fill="#ffffff" stroke="#bbbbbb" stroke-width="1"/>')
text_block(lx + 10, ly + 18, ["Legend"], size=11, weight="bold", anchor="start")
add(f'<rect x="{lx+10}" y="{ly+28}" width="22" height="14" fill="{COMP_FILL}" stroke="{COMP_STROKE}" stroke-width="1.2"/>')
text_block(lx + 40, ly + 39, ["REMS component"], size=10, anchor="start")
add(f'<rect x="{lx+10}" y="{ly+48}" width="22" height="14" fill="{EXT_FILL}" stroke="{EXT_STROKE}" stroke-width="1.2"/>')
text_block(lx + 40, ly + 59, ["External system / actor"], size=10, anchor="start")
add(f'<path d="M{lx+10},{ly+76} L{lx+32},{ly+76}" stroke="{INK}" stroke-width="1.1" marker-end="url(#arr)"/>')
text_block(lx + 40, ly + 80, ["Synchronous request"], size=10, anchor="start")
add(f'<path d="M{lx+10},{ly+96} L{lx+32},{ly+96}" stroke="{INK}" stroke-width="1.1" stroke-dasharray="5,3" marker-end="url(#arr)"/>')
text_block(lx + 40, ly + 100, ["Asynchronous, retried (outbox)"], size=10, anchor="start")

add('</svg>')
open(sys.argv[1], "w").write("\n".join(out))
