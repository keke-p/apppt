// 設定同期（SPEC §7）：端末の登録、キー単位の同期、最新版の一覧、端末の管理画面。
//
//   - POST /api/devices/enroll : 登録番号と引き換えに端末トークンを返す
//   - POST /api/sync           : 変更を送り、前回より新しい値を受け取る（Bearer 端末トークン）
//   - GET  /api/releases       : 各アプリの最新版と署名 URL（Bearer 端末トークン）
//   - GET  /admin/             : 端末の一覧、登録番号の発行、失効（Basic 認証。パスワードが ADMIN_TOKEN）
//
// ADMIN_TOKEN が未設定なら、これらはすべて 404 になる。
package main

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"html/template"
	"io"
	"log"
	"math/big"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"sort"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

const (
	enrollTTL         = 10 * time.Minute
	enrollMaxAttempts = 10
	maxSyncBody       = 4 << 20
	maxValueBytes     = 64 << 10
	maxKeyBytes       = 128
	maxNameBytes      = 100
)

// ---- 保存する状態 ----

type device struct {
	ID         string           `json:"id"`
	Name       string           `json:"name"`
	TokenHash  string           `json:"tokenHash"` // 端末トークンの SHA-256。トークン自体は保存しない
	CreatedAt  time.Time        `json:"createdAt"`
	LastSeenAt time.Time        `json:"lastSeenAt"`
	Installed  map[string]int64 `json:"installed,omitempty"` // ハブが報告した package → versionCode
}

type entry struct {
	Value     json.RawMessage `json:"value"`
	Rev       int64           `json:"rev"`
	UpdatedAt time.Time       `json:"updatedAt"`
	UpdatedBy string          `json:"updatedBy"` // device.ID
}

// schemaKey は同期の単位。スキーマの版が違う設定は混ぜない。
type schemaKey struct {
	App    string
	Schema int
}

func (k schemaKey) MarshalText() ([]byte, error) {
	return fmt.Appendf(nil, "%s@%d", k.App, k.Schema), nil
}

func (k *schemaKey) UnmarshalText(b []byte) error {
	i := strings.LastIndexByte(string(b), '@')
	if i < 0 {
		return fmt.Errorf("bad schema key %q", b)
	}
	k.App = string(b[:i])
	_, err := fmt.Sscanf(string(b[i+1:]), "%d", &k.Schema)
	return err
}

type syncState struct {
	Rev      int64                          `json:"rev"` // サーバー全体で単調に増える
	Devices  []device                       `json:"devices"`
	Settings map[schemaKey]map[string]entry `json:"settings"`
}

// syncStore は状態をメモリに持ち、変更のたびに1つの JSON ファイルへ原子的に書く。
type syncStore struct {
	path string
	mu   sync.Mutex
	st   syncState
}

func openSyncStore(path string) (*syncStore, error) {
	s := &syncStore{path: path, st: syncState{Settings: map[schemaKey]map[string]entry{}}}
	b, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return s, nil
	}
	if err != nil {
		return nil, err
	}
	// 壊れていたら起動を止める。空の状態で始めると、次の書き込みで元のファイルを失う
	if err := json.Unmarshal(b, &s.st); err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	if s.st.Settings == nil {
		s.st.Settings = map[schemaKey]map[string]entry{}
	}
	return s, nil
}

func (s *syncStore) view(f func(*syncState)) {
	s.mu.Lock()
	defer s.mu.Unlock()
	f(&s.st)
}

// update は複製を書き換えて保存し、保存できたときだけ差し替える。
func (s *syncStore) update(f func(*syncState) error) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	next := s.st.clone()
	if err := f(&next); err != nil {
		return err
	}
	b, err := json.MarshalIndent(next, "", " ")
	if err != nil {
		return err
	}
	if err := replaceFileSync(s.path, b); err != nil {
		return err
	}
	s.st = next
	return nil
}

func (st syncState) clone() syncState {
	c := syncState{Rev: st.Rev, Devices: slices.Clone(st.Devices), Settings: make(map[schemaKey]map[string]entry, len(st.Settings))}
	for k, m := range st.Settings {
		n := make(map[string]entry, len(m))
		for key, e := range m {
			n[key] = e // entry の中身は書き換えないので浅い複製でよい
		}
		c.Settings[k] = n
	}
	return c
}

// replaceFileSync は一時ファイル → fsync → rename で path を置き換える（自分だけが読める）。
func replaceFileSync(path string, data []byte) error {
	dir := filepath.Dir(path)
	f, err := os.CreateTemp(dir, ".tmp-"+filepath.Base(path)+"-") // 0600 で作られる
	if err != nil {
		return err
	}
	defer os.Remove(f.Name()) // rename 後は空振り
	if _, err := f.Write(data); err != nil {
		f.Close()
		return err
	}
	if err := f.Sync(); err != nil {
		f.Close()
		return err
	}
	if err := f.Close(); err != nil {
		return err
	}
	if err := os.Rename(f.Name(), path); err != nil {
		return err
	}
	if err := syncDir(dir); err != nil {
		log.Printf("sync %s: %v", dir, err) // rename は済んでいる
	}
	return nil
}

// ---- 登録番号 ----

// enrollment は有効な登録番号を1つだけメモリに持つ（再起動で無効になる）。
type enrollment struct {
	mu       sync.Mutex
	code     string
	expires  time.Time
	attempts int
}

func (e *enrollment) issue(now time.Time) (string, time.Time, error) {
	n, err := rand.Int(rand.Reader, big.NewInt(100_000_000))
	if err != nil {
		return "", time.Time{}, err
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	e.code, e.expires, e.attempts = fmt.Sprintf("%08d", n), now.Add(enrollTTL), 0
	return e.code, e.expires, nil
}

// use は番号が正しければ消費する。間違いが続いたら番号を無効にする（8 桁の総当たりを防ぐ）。
func (e *enrollment) use(code string, now time.Time) bool {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.code == "" || !now.Before(e.expires) {
		e.code = ""
		return false
	}
	if subtle.ConstantTimeCompare([]byte(code), []byte(e.code)) != 1 {
		if e.attempts++; e.attempts >= enrollMaxAttempts {
			e.code = ""
		}
		return false
	}
	e.code = ""
	return true
}

// ---- API ----

func (s *server) syncRoutes(mux *http.ServeMux) {
	if s.cfg.AdminToken == "" {
		return
	}
	mux.HandleFunc("POST /api/devices/enroll", s.handleEnroll)
	mux.HandleFunc("POST /api/sync", s.handleSync)
	mux.HandleFunc("GET /api/releases", s.handleReleases)
	mux.HandleFunc("GET /admin/{$}", s.admin(s.handleAdmin))
	mux.HandleFunc("POST /admin/enroll-code", s.admin(s.handleIssueCode))
	mux.HandleFunc("POST /admin/revoke", s.admin(s.handleRevoke))
}

func hashToken(t string) string {
	h := sha256.Sum256([]byte(t))
	return hex.EncodeToString(h[:])
}

// deviceOf は端末トークンの持ち主を返す。
func (s *server) deviceOf(r *http.Request) (device, bool) {
	tok, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
	if !ok || tok == "" {
		return device{}, false
	}
	want := []byte(hashToken(tok))
	var found device
	hit := false
	s.sync.view(func(st *syncState) {
		for _, d := range st.Devices {
			if subtle.ConstantTimeCompare([]byte(d.TokenHash), want) == 1 {
				found, hit = d, true
			}
		}
	})
	return found, hit
}

func readJSON(w http.ResponseWriter, r *http.Request, limit int64, v any) bool {
	b, err := io.ReadAll(http.MaxBytesReader(w, r.Body, limit))
	if err != nil {
		httpErr(w, http.StatusRequestEntityTooLarge, "body too large")
		return false
	}
	if err := json.Unmarshal(b, v); err != nil {
		httpErr(w, http.StatusBadRequest, "invalid json")
		return false
	}
	return true
}

func (s *server) handleEnroll(w http.ResponseWriter, r *http.Request) {
	var req struct{ Code, Name string }
	if !readJSON(w, r, 4<<10, &req) {
		return
	}
	req.Name = strings.TrimSpace(req.Name)
	if req.Name == "" || len(req.Name) > maxNameBytes || !utf8.ValidString(req.Name) {
		httpErr(w, http.StatusBadRequest, "name required (<=100 bytes)")
		return
	}
	now := time.Now().UTC()
	if !s.enroll.use(req.Code, now) {
		httpErr(w, http.StatusForbidden, "invalid or expired code")
		return
	}
	token := make([]byte, 32)
	id := make([]byte, 6)
	rand.Read(token)
	rand.Read(id)
	tok := base64.RawURLEncoding.EncodeToString(token)
	d := device{ID: hex.EncodeToString(id), Name: req.Name, TokenHash: hashToken(tok), CreatedAt: now, LastSeenAt: now}
	if err := s.sync.update(func(st *syncState) error { st.Devices = append(st.Devices, d); return nil }); err != nil {
		log.Printf("sync store: %v", err)
		httpErr(w, http.StatusInternalServerError, "save failed")
		return
	}
	log.Printf("device enrolled: %s %q", d.ID, d.Name)
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusCreated, map[string]string{"deviceId": d.ID, "token": tok})
}

type syncChange struct {
	App     string          `json:"app"`
	Schema  int             `json:"schemaVersion"`
	Key     string          `json:"key"`
	Value   json.RawMessage `json:"value"`
	BaseRev int64           `json:"baseRev"` // 送り手が最後に見た rev。初めてのキーは 0
}

type syncEntry struct {
	App    string          `json:"app"`
	Schema int             `json:"schemaVersion"`
	Key    string          `json:"key"`
	Value  json.RawMessage `json:"value"`
	Rev    int64           `json:"rev"`
}

type syncRef struct {
	App    string `json:"app"`
	Schema int    `json:"schemaVersion"`
	Key    string `json:"key"`
	Reason string `json:"reason,omitempty"`
}

type syncResponse struct {
	Rev       int64       `json:"rev"`
	Entries   []syncEntry `json:"entries"`   // since より新しい値と、衝突したキーの今の値
	Conflicts []syncRef   `json:"conflicts"` // 採用しなかった変更。値は entries にある
	Rejected  []syncRef   `json:"rejected"`  // 形式が不正で、送り直しても通らない変更
}

func (c syncChange) problem() string {
	switch {
	case !rePackage.MatchString(c.App) || len(c.App) > 255:
		return "invalid app"
	case c.Schema < 1:
		return "invalid schemaVersion"
	case c.Key == "" || len(c.Key) > maxKeyBytes:
		return "invalid key"
	case len(c.Value) == 0:
		return "value required"
	case len(c.Value) > maxValueBytes:
		return "value too large"
	}
	return ""
}

func (s *server) handleSync(w http.ResponseWriter, r *http.Request) {
	d, ok := s.deviceOf(r)
	if !ok {
		httpErr(w, http.StatusUnauthorized, "unauthorized")
		return
	}
	var req struct {
		Since     int64            `json:"since"`
		Changes   []syncChange     `json:"changes"`
		Installed map[string]int64 `json:"installed"`
	}
	if !readJSON(w, r, maxSyncBody, &req) {
		return
	}
	res := syncResponse{Entries: []syncEntry{}, Conflicts: []syncRef{}, Rejected: []syncRef{}}
	now := time.Now().UTC()
	errRevoked := errors.New("revoked")
	err := s.sync.update(func(st *syncState) error {
		i := slices.IndexFunc(st.Devices, func(x device) bool { return x.ID == d.ID })
		if i < 0 {
			return errRevoked // 認証の後に失効した
		}
		st.Devices[i].LastSeenAt = now
		if req.Installed != nil {
			st.Devices[i].Installed = req.Installed
		}
		forced := map[schemaKey]map[string]bool{} // since に関係なく返すキー
		for _, c := range req.Changes {
			ref := syncRef{App: c.App, Schema: c.Schema, Key: c.Key}
			if ref.Reason = c.problem(); ref.Reason != "" {
				res.Rejected = append(res.Rejected, ref)
				continue
			}
			k := schemaKey{c.App, c.Schema}
			if forced[k] == nil {
				forced[k] = map[string]bool{}
			}
			forced[k][c.Key] = true
			cur, exists := st.Settings[k][c.Key]
			if exists && sameJSON(cur.Value, c.Value) {
				continue // 応答が届かず送り直した場合も、ここで済む
			}
			if exists && cur.Rev != c.BaseRev {
				res.Conflicts = append(res.Conflicts, ref)
				continue
			}
			if st.Settings[k] == nil {
				st.Settings[k] = map[string]entry{}
			}
			st.Rev++
			st.Settings[k][c.Key] = entry{Value: c.Value, Rev: st.Rev, UpdatedAt: now, UpdatedBy: d.ID}
		}
		since := req.Since
		if since > st.Rev {
			since = 0 // サーバーを古いバックアップから戻した。全部渡して揃え直す
		}
		for k, m := range st.Settings {
			for key, e := range m {
				if e.Rev > since || forced[k][key] {
					res.Entries = append(res.Entries, syncEntry{k.App, k.Schema, key, e.Value, e.Rev})
				}
			}
		}
		res.Rev = st.Rev
		return nil
	})
	if errors.Is(err, errRevoked) {
		httpErr(w, http.StatusUnauthorized, "unauthorized")
		return
	}
	if err != nil {
		log.Printf("sync store: %v", err)
		httpErr(w, http.StatusInternalServerError, "save failed")
		return
	}
	sort.Slice(res.Entries, func(i, j int) bool { return res.Entries[i].Rev < res.Entries[j].Rev })
	if len(req.Changes) > 0 {
		log.Printf("sync %s: changes=%d conflicts=%d rejected=%d", d.ID, len(req.Changes), len(res.Conflicts), len(res.Rejected))
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, res)
}

// sameJSON は空白やオブジェクトのキーの順序を無視して比べる。
func sameJSON(a, b json.RawMessage) bool {
	parse := func(r json.RawMessage) (v any) {
		d := json.NewDecoder(strings.NewReader(string(r)))
		d.UseNumber()
		d.Decode(&v)
		return v
	}
	return reflect.DeepEqual(parse(a), parse(b))
}

type release struct {
	Package     string    `json:"package"`
	Label       string    `json:"label"`
	VersionCode int64     `json:"versionCode"`
	VersionName string    `json:"versionName"`
	Changelog   string    `json:"changelog"`
	UploadedAt  time.Time `json:"uploadedAt"`
	DownloadURL string    `json:"downloadUrl"`
}

func (s *server) handleReleases(w http.ResponseWriter, r *http.Request) {
	if _, ok := s.deviceOf(r); !ok {
		httpErr(w, http.StatusUnauthorized, "unauthorized")
		return
	}
	out := []release{}
	for _, m := range s.latestAll() {
		out = append(out, release{m.Package, m.Label, m.VersionCode, m.VersionName, m.Changelog, m.UploadedAt,
			s.signedURL(m.Package, m.VersionCode, s.cfg.PageLinkTTL)})
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, map[string]any{"releases": out})
}

// latestAll は全アプリの最新版を、新しく配布した順に返す。
func (s *server) latestAll() []meta {
	entries, _ := os.ReadDir(filepath.Join(s.cfg.DataDir, "apps"))
	var out []meta
	for _, e := range entries {
		if e.IsDir() && rePackage.MatchString(e.Name()) {
			if m, ok := s.latest(e.Name()); ok {
				out = append(out, m)
			}
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].UploadedAt.After(out[j].UploadedAt) })
	return out
}

// ---- 管理画面 ----

// admin は Basic 認証（ユーザー名は何でもよい）と、他サイトからの POST の拒否を行う。
func (s *server) admin(h http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		_, pw, _ := r.BasicAuth()
		if subtle.ConstantTimeCompare([]byte(pw), []byte(s.cfg.AdminToken)) != 1 {
			w.Header().Set("WWW-Authenticate", `Basic realm="apppt admin", charset="UTF-8"`)
			httpErr(w, http.StatusUnauthorized, "unauthorized")
			return
		}
		if r.Method == http.MethodPost && !s.sameOrigin(r) {
			httpErr(w, http.StatusForbidden, "cross-origin request")
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Referrer-Policy", "same-origin")
		w.Header().Set("X-Frame-Options", "DENY")
		h(w, r)
	}
}

// sameOrigin：ブラウザは Basic 認証の情報を他サイトからの POST にも付けるので、送信元を確かめる。
func (s *server) sameOrigin(r *http.Request) bool {
	if o := r.Header.Get("Origin"); o != "" {
		base, err := url.Parse(s.cfg.PublicBaseURL)
		return err == nil && o == base.Scheme+"://"+base.Host
	}
	site := r.Header.Get("Sec-Fetch-Site")
	return site == "" || site == "same-origin" // どちらのヘッダーも無いのはブラウザ以外（curl など）
}

type adminApp struct {
	Label     string
	Installed int64
	Latest    int64
}

type adminDevice struct {
	device
	Apps []adminApp
}

func (s *server) handleAdmin(w http.ResponseWriter, r *http.Request) {
	s.renderAdmin(w, "", time.Time{})
}

func (s *server) handleIssueCode(w http.ResponseWriter, r *http.Request) {
	code, exp, err := s.enroll.issue(time.Now())
	if err != nil {
		httpErr(w, http.StatusInternalServerError, "random failed")
		return
	}
	s.renderAdmin(w, code, exp)
}

func (s *server) handleRevoke(w http.ResponseWriter, r *http.Request) {
	id := r.FormValue("id")
	err := s.sync.update(func(st *syncState) error {
		st.Devices = slices.DeleteFunc(st.Devices, func(d device) bool { return d.ID == id })
		return nil
	})
	if err != nil {
		log.Printf("sync store: %v", err)
		httpErr(w, http.StatusInternalServerError, "save failed")
		return
	}
	log.Printf("device revoked: %q", id)
	http.Redirect(w, r, "/admin/", http.StatusSeeOther)
}

func (s *server) renderAdmin(w http.ResponseWriter, code string, exp time.Time) {
	latest := s.latestAll()
	var devs []adminDevice
	s.sync.view(func(st *syncState) {
		for _, d := range st.Devices {
			a := adminDevice{device: d}
			for _, m := range latest {
				if v, ok := d.Installed[m.Package]; ok {
					a.Apps = append(a.Apps, adminApp{m.Label, v, m.VersionCode})
				}
			}
			devs = append(devs, a)
		}
	})
	if code != "" {
		code = code[:4] + " " + code[4:]
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	if err := adminPage.Execute(w, map[string]any{"Devices": devs, "Code": code, "Expires": exp, "Base": s.cfg.PublicBaseURL}); err != nil {
		log.Printf("template: %v", err)
	}
}

var adminPage = template.Must(template.New("admin").Funcs(template.FuncMap{"fmtTime": fmtTime}).Parse(`<!doctype html>
<html lang="ja"><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="robots" content="noindex">
<title>端末の管理</title>
<style>` + pageCSS + `
.code{font-size:2rem;font-weight:700;letter-spacing:.1em;text-align:center;font-variant-numeric:tabular-nums}
button{font:inherit;border-radius:10px;padding:.6rem 1rem;border:1px solid var(--bd);background:none;color:var(--fg)}
button.main{width:100%;background:var(--ac);border-color:var(--ac);color:#fff;font-weight:600}
.old{color:#c2410c}
</style></head><body><main>
<h1>端末の管理</h1>
<section class="app">
{{if .Code}}
  <div class="code">{{.Code}}</div>
  <p class="meta">ハブアプリに、サーバー <b>{{.Base}}</b> とこの番号を入力してください。{{fmtTime .Expires}} まで、1台だけに使えます。</p>
{{end}}
  <form method="post" action="/admin/enroll-code"><button class="main">登録番号を発行する</button></form>
</section>
{{range .Devices}}
<section class="app">
  <div class="name">{{.Name}}</div>
  <div class="meta">最終同期 {{fmtTime .LastSeenAt}} · 登録 {{fmtTime .CreatedAt}} · ID {{.ID}}</div>
  {{range .Apps}}<div class="log" style="margin:.25rem 0">{{.Label}}：{{.Installed}}{{if lt .Installed .Latest}} <span class="old">（最新は {{.Latest}}）</span>{{end}}</div>{{end}}
  <form method="post" action="/admin/revoke" onsubmit="return confirm('この端末を失効させますか？')" style="margin-top:.75rem"><input type="hidden" name="id" value="{{.ID}}"><button>失効させる</button></form>
</section>
{{else}}
<p>登録した端末はまだありません。</p>
{{end}}
</main></body></html>`))
