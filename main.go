// apppt: 個人用 Android アプリ配布サーバー
//
// - POST /api/upload        : APK をアップロードし、ntfy へ通知（Bearer UPLOAD_TOKEN）
// - GET  /dl/{pkg}/{code}   : 期限付き署名 URL で APK を配信（?exp=...&sig=...）
// - GET  /v/{VIEW_TOKEN}/   : 最新版一覧ページ（リンクは開くたびに新しく署名）
// - GET  /healthz           : ヘルスチェック
// - 設定同期と端末の管理      : sync.go
//
// 依存は標準ライブラリのみ。メタデータは DATA_DIR/apps/{pkg}/{code}/meta.json、
// 同期する設定と端末の情報は DATA_DIR/sync.json に保存する。
package main

import (
	"bytes"
	"crypto/hmac"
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
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

type config struct {
	Listen        string
	DataDir       string
	PublicBaseURL string
	SigningKey    []byte
	UploadToken   string
	ViewToken     string
	AdminToken    string        // 空なら設定同期を無効にする
	LinkTTL       time.Duration // 通知に載せる URL の有効期限
	PageLinkTTL   time.Duration // 一覧ページに載せる URL の有効期限
	NtfyURL       string
	NtfyToken     string
	DefaultTopic  string
	MaxUploadMB   int64
	KeepVersions  int
}

type meta struct {
	Package     string    `json:"package"`
	Label       string    `json:"label"`
	VersionCode int64     `json:"versionCode"`
	VersionName string    `json:"versionName"`
	Changelog   string    `json:"changelog"`
	SHA256      string    `json:"sha256"`
	Size        int64     `json:"size"`
	UploadedAt  time.Time `json:"uploadedAt"`
}

var (
	rePackage = regexp.MustCompile(`^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$`)
	reTopic   = regexp.MustCompile(`^[-_A-Za-z0-9]{1,64}$`)
	reUnsafe  = regexp.MustCompile(`[^A-Za-z0-9._-]+`)
)

type server struct {
	cfg  config
	mu   sync.Mutex // アップロードと削除の直列化
	page *template.Template
	http *http.Client

	sync   *syncStore
	enroll enrollment
}

func main() {
	cfg, err := loadConfig()
	if err != nil {
		log.Fatalf("config: %v", err)
	}
	if err := os.MkdirAll(filepath.Join(cfg.DataDir, "apps"), 0o755); err != nil {
		log.Fatalf("data dir: %v", err)
	}
	s, err := newServer(cfg)
	if err != nil {
		log.Fatalf("sync store: %v", err)
	}

	log.Printf("apppt listening on %s (base %s)", cfg.Listen, cfg.PublicBaseURL)
	srv := &http.Server{
		Addr:              cfg.Listen,
		Handler:           logRequests(s.routes()),
		ReadHeaderTimeout: 10 * time.Second,
	}
	log.Fatal(srv.ListenAndServe())
}

func newServer(cfg config) (*server, error) {
	st, err := openSyncStore(filepath.Join(cfg.DataDir, "sync.json"))
	if err != nil {
		return nil, err
	}
	return &server{
		sync: st,
		cfg:  cfg,
		page: template.Must(template.New("page").Funcs(template.FuncMap{"fmtTime": fmtTime, "fmtSize": fmtSize}).Parse(pageHTML)),
		http: &http.Client{Timeout: 15 * time.Second},
	}, nil
}

func (s *server) routes() *http.ServeMux {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) { io.WriteString(w, "ok\n") })
	mux.HandleFunc("POST /api/upload", s.handleUpload)
	mux.HandleFunc("GET /dl/{pkg}/{code}", s.handleDownload)
	mux.HandleFunc("GET /v/{token}/", s.handleIndex)
	s.syncRoutes(mux)
	return mux
}

func loadConfig() (config, error) {
	c := config{
		Listen:        env("LISTEN", ":8080"),
		DataDir:       env("DATA_DIR", "/data"),
		PublicBaseURL: strings.TrimRight(os.Getenv("PUBLIC_BASE_URL"), "/"),
		UploadToken:   os.Getenv("UPLOAD_TOKEN"),
		ViewToken:     os.Getenv("VIEW_TOKEN"),
		AdminToken:    os.Getenv("ADMIN_TOKEN"),
		NtfyURL:       strings.TrimRight(os.Getenv("NTFY_URL"), "/"),
		NtfyToken:     os.Getenv("NTFY_TOKEN"),
		DefaultTopic:  env("NTFY_DEFAULT_TOPIC", "apps-all"),
	}
	key := os.Getenv("SIGNING_KEY")
	var missing []string
	for name, v := range map[string]string{"PUBLIC_BASE_URL": c.PublicBaseURL, "SIGNING_KEY": key, "UPLOAD_TOKEN": c.UploadToken, "VIEW_TOKEN": c.ViewToken} {
		if v == "" {
			missing = append(missing, name)
		}
	}
	if len(missing) > 0 {
		sort.Strings(missing)
		return c, fmt.Errorf("missing env: %s", strings.Join(missing, ", "))
	}
	if len(key) < 32 || len(c.UploadToken) < 24 || len(c.ViewToken) < 24 {
		return c, errors.New("SIGNING_KEY must be >=32 chars, UPLOAD_TOKEN and VIEW_TOKEN >=24 chars")
	}
	if c.AdminToken != "" && len(c.AdminToken) < 24 {
		return c, errors.New("ADMIN_TOKEN must be >=24 chars")
	}
	c.SigningKey = []byte(key)
	var err error
	if c.LinkTTL, err = time.ParseDuration(env("LINK_TTL", "72h")); err != nil {
		return c, fmt.Errorf("LINK_TTL: %w", err)
	}
	if c.PageLinkTTL, err = time.ParseDuration(env("PAGE_LINK_TTL", "1h")); err != nil {
		return c, fmt.Errorf("PAGE_LINK_TTL: %w", err)
	}
	if c.MaxUploadMB, err = strconv.ParseInt(env("MAX_UPLOAD_MB", "300"), 10, 64); err != nil {
		return c, fmt.Errorf("MAX_UPLOAD_MB: %w", err)
	}
	if c.KeepVersions, err = strconv.Atoi(env("KEEP_VERSIONS", "5")); err != nil {
		return c, fmt.Errorf("KEEP_VERSIONS: %w", err)
	}
	if !reTopic.MatchString(c.DefaultTopic) {
		return c, errors.New("NTFY_DEFAULT_TOPIC: invalid topic name")
	}
	return c, nil
}

func env(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

// ---- 署名 URL ----

func (s *server) sign(pkg string, code, exp int64) string {
	m := hmac.New(sha256.New, s.cfg.SigningKey)
	fmt.Fprintf(m, "dl\n%s\n%d\n%d", pkg, code, exp)
	return base64.RawURLEncoding.EncodeToString(m.Sum(nil))
}

func (s *server) signedURL(pkg string, code int64, ttl time.Duration) string {
	exp := time.Now().Add(ttl).Unix()
	q := url.Values{"exp": {strconv.FormatInt(exp, 10)}, "sig": {s.sign(pkg, code, exp)}}
	return fmt.Sprintf("%s/dl/%s/%d?%s", s.cfg.PublicBaseURL, pkg, code, q.Encode())
}

func (s *server) indexURL() string {
	return fmt.Sprintf("%s/v/%s/", s.cfg.PublicBaseURL, s.cfg.ViewToken)
}

// hubLink はハブアプリの登録画面を、このサーバーの URL を入れた状態で開くリンク。同期が無効なら空。
func (s *server) hubLink() template.URL {
	if s.cfg.AdminToken == "" {
		return ""
	}
	return template.URL("apppt-hub://enroll?" + url.Values{"server": {s.cfg.PublicBaseURL}}.Encode())
}

// ---- アップロード ----

type uploadResult struct {
	Package     string   `json:"package"`
	VersionCode int64    `json:"versionCode"`
	VersionName string   `json:"versionName"`
	SHA256      string   `json:"sha256"`
	Size        int64    `json:"size"`
	DownloadURL string   `json:"downloadUrl"`
	Notified    []string `json:"notified"`
	NotifyError string   `json:"notifyError,omitempty"`
	Pruned      []int64  `json:"pruned,omitempty"`
}

func (s *server) handleUpload(w http.ResponseWriter, r *http.Request) {
	if !bearerOK(r, s.cfg.UploadToken) {
		httpErr(w, http.StatusUnauthorized, "unauthorized")
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, s.cfg.MaxUploadMB<<20)
	if err := r.ParseMultipartForm(32 << 20); err != nil {
		httpErr(w, http.StatusBadRequest, "multipart: "+err.Error())
		return
	}
	defer r.MultipartForm.RemoveAll()

	m := meta{
		Package:     strings.TrimSpace(r.FormValue("package")),
		Label:       strings.TrimSpace(r.FormValue("label")),
		VersionName: strings.TrimSpace(r.FormValue("versionName")),
		Changelog:   strings.TrimSpace(r.FormValue("changelog")),
		UploadedAt:  time.Now().UTC(),
	}
	if !rePackage.MatchString(m.Package) || len(m.Package) > 255 {
		httpErr(w, http.StatusBadRequest, "invalid package")
		return
	}
	code, err := strconv.ParseInt(r.FormValue("versionCode"), 10, 64)
	if err != nil || code <= 0 {
		httpErr(w, http.StatusBadRequest, "invalid versionCode")
		return
	}
	m.VersionCode = code
	if m.VersionName == "" || len(m.VersionName) > 64 || len(m.Label) > 100 || len(m.Changelog) > 4000 {
		httpErr(w, http.StatusBadRequest, "versionName required; label<=100, versionName<=64, changelog<=4000 bytes")
		return
	}
	if m.Label == "" {
		m.Label = m.Package
	}
	topics, err := parseTopics(r.FormValue("topics"), s.cfg.DefaultTopic)
	if err != nil {
		httpErr(w, http.StatusBadRequest, err.Error())
		return
	}
	notify := r.FormValue("notify") != "false"

	f, _, err := r.FormFile("apk")
	if err != nil {
		httpErr(w, http.StatusBadRequest, "apk file required")
		return
	}
	defer f.Close()

	s.mu.Lock()
	defer s.mu.Unlock()

	appDir := filepath.Join(s.cfg.DataDir, "apps", m.Package)
	verDir := filepath.Join(appDir, strconv.FormatInt(code, 10))
	if _, err := os.Stat(verDir); err == nil {
		httpErr(w, http.StatusConflict, "this versionCode already exists")
		return
	}
	if latest, ok := s.latest(m.Package); ok && code < latest.VersionCode {
		httpErr(w, http.StatusConflict, fmt.Sprintf("versionCode %d is lower than latest %d (Android cannot downgrade in place)", code, latest.VersionCode))
		return
	}
	if err := os.MkdirAll(appDir, 0o755); err != nil {
		httpErr(w, http.StatusInternalServerError, "mkdir failed")
		return
	}
	tmpDir, err := os.MkdirTemp(appDir, ".upload-")
	if err != nil {
		httpErr(w, http.StatusInternalServerError, "tmp failed")
		return
	}
	defer os.RemoveAll(tmpDir) // rename 後は空振り

	if err := writeAPK(f, filepath.Join(tmpDir, "app.apk"), &m); err != nil {
		httpErr(w, http.StatusBadRequest, err.Error())
		return
	}
	mj, _ := json.MarshalIndent(m, "", "  ")
	if err := writeFileSync(filepath.Join(tmpDir, "meta.json"), mj); err != nil {
		httpErr(w, http.StatusInternalServerError, "write meta failed")
		return
	}
	// 一時ディレクトリ内のエントリを確定させてから rename し、rename 自体も親で確定させる
	if err := syncDir(tmpDir); err != nil {
		httpErr(w, http.StatusInternalServerError, "sync failed")
		return
	}
	if err := os.Rename(tmpDir, verDir); err != nil {
		httpErr(w, http.StatusInternalServerError, "commit failed")
		return
	}
	// rename 先の appDir と、初回アップロードで作った appDir 自体のエントリ（apps/）を確定させる。
	// rename は済んでいて版は公開済みなので、ここでの失敗は記録だけにする
	for _, d := range []string{appDir, filepath.Dir(appDir)} {
		if err := syncDir(d); err != nil {
			log.Printf("sync %s: %v", d, err)
		}
	}

	res := uploadResult{
		Package: m.Package, VersionCode: code, VersionName: m.VersionName,
		SHA256: m.SHA256, Size: m.Size, DownloadURL: s.signedURL(m.Package, code, s.cfg.LinkTTL),
		Notified: []string{},
	}
	res.Pruned = s.prune(m.Package)

	if notify && s.cfg.NtfyURL != "" {
		for _, t := range topics {
			if err := s.notify(t, m, res.DownloadURL); err != nil {
				log.Printf("ntfy %s: %v", t, err)
				res.NotifyError = err.Error()
				continue
			}
			res.Notified = append(res.Notified, t)
		}
	}
	log.Printf("uploaded %s %s (%d) sha256=%s notified=%v", m.Package, m.VersionName, code, m.SHA256, res.Notified)
	writeJSON(w, http.StatusCreated, res)
}

func writeAPK(src io.Reader, dst string, m *meta) error {
	out, err := os.OpenFile(dst, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o644)
	if err != nil {
		return errors.New("create failed")
	}
	defer out.Close()
	h := sha256.New()
	head := make([]byte, 4)
	n, _ := io.ReadFull(src, head)
	if n < 4 || !bytes.Equal(head, []byte("PK\x03\x04")) {
		return errors.New("not an APK (zip signature missing)")
	}
	size, err := io.Copy(io.MultiWriter(out, h), io.MultiReader(bytes.NewReader(head), src))
	if err != nil {
		return errors.New("write failed: " + err.Error())
	}
	if err := out.Sync(); err != nil {
		return errors.New("sync failed")
	}
	m.Size = size
	m.SHA256 = hex.EncodeToString(h.Sum(nil))
	return nil
}

// writeFileSync は新しいファイルを書いて fsync する（既にあれば失敗する）。
func writeFileSync(path string, data []byte) error {
	f, err := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o644)
	if err != nil {
		return err
	}
	if _, err := f.Write(data); err != nil {
		f.Close()
		return err
	}
	if err := f.Sync(); err != nil {
		f.Close()
		return err
	}
	return f.Close()
}

// syncDir はディレクトリを fsync し、作成・rename したエントリを永続化する。
func syncDir(dir string) error {
	d, err := os.Open(dir)
	if err != nil {
		return err
	}
	defer d.Close()
	return d.Sync()
}

func parseTopics(raw, def string) ([]string, error) {
	if strings.TrimSpace(raw) == "" {
		return []string{def}, nil
	}
	var out []string
	seen := map[string]bool{}
	for _, t := range strings.Split(raw, ",") {
		t = strings.TrimSpace(t)
		if t == "" || seen[t] {
			continue
		}
		if !reTopic.MatchString(t) {
			return nil, fmt.Errorf("invalid topic %q", t)
		}
		seen[t] = true
		out = append(out, t)
	}
	if len(out) == 0 || len(out) > 20 {
		return nil, errors.New("topics: 1-20 entries")
	}
	return out, nil
}

// prune は古い版を KEEP_VERSIONS 件だけ残して削除する（呼び出し元でロック済み）。
func (s *server) prune(pkg string) []int64 {
	if s.cfg.KeepVersions <= 0 {
		return nil
	}
	vs := s.versions(pkg)
	var removed []int64
	for i := s.cfg.KeepVersions; i < len(vs); i++ {
		dir := filepath.Join(s.cfg.DataDir, "apps", pkg, strconv.FormatInt(vs[i].VersionCode, 10))
		if err := os.RemoveAll(dir); err == nil {
			removed = append(removed, vs[i].VersionCode)
		}
	}
	return removed
}

// ---- ntfy 通知（JSON 形式で送るので日本語タイトルも安全） ----

type ntfyAction struct {
	Action string `json:"action"`
	Label  string `json:"label"`
	URL    string `json:"url"`
	Clear  bool   `json:"clear,omitempty"`
}

func (s *server) notify(topic string, m meta, dl string) error {
	msg := fmt.Sprintf("%s %s (%d) を配布しました。タップでダウンロード（%s まで有効）",
		m.Label, m.VersionName, m.VersionCode, time.Now().Add(s.cfg.LinkTTL).In(jst).Format("1/2 15:04"))
	if m.Changelog != "" {
		msg += "\n\n" + m.Changelog
	}
	body, _ := json.Marshal(map[string]any{
		"topic":   topic,
		"title":   "更新: " + m.Label + " " + m.VersionName,
		"message": msg,
		"click":   dl,
		"tags":    []string{"package"},
		"actions": []ntfyAction{
			{Action: "view", Label: "ダウンロード", URL: dl, Clear: true},
			{Action: "view", Label: "一覧", URL: s.indexURL()},
		},
	})
	req, err := http.NewRequest(http.MethodPost, s.cfg.NtfyURL+"/", bytes.NewReader(body))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	if s.cfg.NtfyToken != "" {
		req.Header.Set("Authorization", "Bearer "+s.cfg.NtfyToken)
	}
	resp, err := s.http.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode/100 != 2 {
		b, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
		return fmt.Errorf("ntfy status %d: %s", resp.StatusCode, strings.TrimSpace(string(b)))
	}
	return nil
}

// ---- ダウンロード ----

func (s *server) handleDownload(w http.ResponseWriter, r *http.Request) {
	pkg := r.PathValue("pkg")
	code, err := strconv.ParseInt(strings.TrimSuffix(r.PathValue("code"), ".apk"), 10, 64)
	if !rePackage.MatchString(pkg) || err != nil || code <= 0 {
		http.NotFound(w, r)
		return
	}
	exp, err := strconv.ParseInt(r.URL.Query().Get("exp"), 10, 64)
	sig := r.URL.Query().Get("sig")
	if err != nil || sig == "" || !hmac.Equal([]byte(sig), []byte(s.sign(pkg, code, exp))) {
		msgPage(w, http.StatusForbidden, "リンクが正しくありません", "URL が途中で切れていないか確認してください。")
		return
	}
	if time.Now().Unix() > exp {
		msgPage(w, http.StatusGone, "リンクの有効期限が切れています", "ブックマークしている一覧ページから最新版を取得してください。")
		return
	}
	dir := filepath.Join(s.cfg.DataDir, "apps", pkg, strconv.FormatInt(code, 10))
	m, err := readMeta(dir)
	if err != nil {
		msgPage(w, http.StatusNotFound, "このバージョンは削除されています", "一覧ページから最新版を取得してください。")
		return
	}
	f, err := os.Open(filepath.Join(dir, "app.apk"))
	if err != nil {
		http.NotFound(w, r)
		return
	}
	defer f.Close()
	name := fmt.Sprintf("%s-%s-%d.apk", pkg, reUnsafe.ReplaceAllString(m.VersionName, "_"), code)
	w.Header().Set("Content-Type", "application/vnd.android.package-archive")
	w.Header().Set("Content-Disposition", fmt.Sprintf(`attachment; filename="%s"`, name))
	w.Header().Set("Cache-Control", "private, no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	http.ServeContent(w, r, name, m.UploadedAt, f) // Range 対応（途中から再開できる）
}

// ---- 一覧ページ ----

type pageApp struct {
	Latest    meta
	LatestURL string
	Older     []meta
	OlderURLs map[int64]string
}

func (s *server) handleIndex(w http.ResponseWriter, r *http.Request) {
	if subtle.ConstantTimeCompare([]byte(r.PathValue("token")), []byte(s.cfg.ViewToken)) != 1 {
		http.NotFound(w, r)
		return
	}
	entries, _ := os.ReadDir(filepath.Join(s.cfg.DataDir, "apps"))
	var apps []pageApp
	for _, e := range entries {
		if !e.IsDir() || !rePackage.MatchString(e.Name()) {
			continue
		}
		vs := s.versions(e.Name())
		if len(vs) == 0 {
			continue
		}
		a := pageApp{Latest: vs[0], LatestURL: s.signedURL(vs[0].Package, vs[0].VersionCode, s.cfg.PageLinkTTL), OlderURLs: map[int64]string{}}
		for _, o := range vs[1:] {
			a.Older = append(a.Older, o)
			a.OlderURLs[o.VersionCode] = s.signedURL(o.Package, o.VersionCode, s.cfg.PageLinkTTL)
		}
		apps = append(apps, a)
	}
	sort.Slice(apps, func(i, j int) bool { return apps[i].Latest.UploadedAt.After(apps[j].Latest.UploadedAt) })
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Referrer-Policy", "no-referrer")
	w.Header().Set("X-Robots-Tag", "noindex")
	if err := s.page.Execute(w, map[string]any{"Apps": apps, "TTL": s.cfg.PageLinkTTL.String(), "Hub": s.hubLink()}); err != nil {
		log.Printf("template: %v", err)
	}
}

// versions は新しい順（versionCode 降順）に返す。
func (s *server) versions(pkg string) []meta {
	appDir := filepath.Join(s.cfg.DataDir, "apps", pkg)
	entries, _ := os.ReadDir(appDir)
	var out []meta
	for _, e := range entries {
		if !e.IsDir() || strings.HasPrefix(e.Name(), ".") {
			continue
		}
		if m, err := readMeta(filepath.Join(appDir, e.Name())); err == nil {
			out = append(out, m)
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].VersionCode > out[j].VersionCode })
	return out
}

func (s *server) latest(pkg string) (meta, bool) {
	vs := s.versions(pkg)
	if len(vs) == 0 {
		return meta{}, false
	}
	return vs[0], true
}

func readMeta(dir string) (meta, error) {
	var m meta
	b, err := os.ReadFile(filepath.Join(dir, "meta.json"))
	if err != nil {
		return m, err
	}
	return m, json.Unmarshal(b, &m)
}

// ---- 共通 ----

var jst = time.FixedZone("JST", 9*3600)

func fmtTime(t time.Time) string { return t.In(jst).Format("2006-01-02 15:04") }
func fmtSize(n int64) string     { return fmt.Sprintf("%.1f MB", float64(n)/1024/1024) }

func bearerOK(r *http.Request, token string) bool {
	h := r.Header.Get("Authorization")
	got, ok := strings.CutPrefix(h, "Bearer ")
	return ok && subtle.ConstantTimeCompare([]byte(got), []byte(token)) == 1
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(code)
	enc := json.NewEncoder(w)
	enc.SetIndent("", "  ")
	enc.Encode(v)
}

func httpErr(w http.ResponseWriter, code int, msg string) {
	writeJSON(w, code, map[string]string{"error": msg})
}

func msgPage(w http.ResponseWriter, code int, title, body string) {
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	fmt.Fprintf(w, `<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>%s</title><body style="font-family:system-ui,sans-serif;max-width:32rem;margin:3rem auto;padding:0 1rem;line-height:1.7"><h1 style="font-size:1.2rem">%s</h1><p>%s</p></body>`,
		template.HTMLEscapeString(title), template.HTMLEscapeString(title), template.HTMLEscapeString(body))
}

type statusWriter struct {
	http.ResponseWriter
	code int
}

func (w *statusWriter) WriteHeader(c int) { w.code = c; w.ResponseWriter.WriteHeader(c) }

func logRequests(h http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sw := &statusWriter{ResponseWriter: w, code: 200}
		start := time.Now()
		h.ServeHTTP(sw, r)
		p := r.URL.Path
		if strings.HasPrefix(p, "/v/") {
			p = "/v/***/" // 閲覧トークンをログに残さない
		}
		if r.URL.Path != "/healthz" {
			log.Printf("%s %s %d %s", r.Method, p, sw.code, time.Since(start).Round(time.Millisecond))
		}
	})
}

const pageCSS = `:root{color-scheme:light dark;--fg:#1d1d1f;--mut:#6e6e73;--bd:#d2d2d7;--bg:#fff;--card:#f5f5f7;--ac:#0a66c2}
@media(prefers-color-scheme:dark){:root{--fg:#f5f5f7;--mut:#a1a1a6;--bd:#3a3a3c;--bg:#000;--card:#1c1c1e;--ac:#4ea1ff}}
body{font-family:system-ui,-apple-system,"Noto Sans JP",sans-serif;background:var(--bg);color:var(--fg);margin:0;padding:1rem;line-height:1.6}
main{max-width:40rem;margin:0 auto}
h1{font-size:1.25rem;margin:.5rem 0 1rem}
.app{background:var(--card);border:1px solid var(--bd);border-radius:12px;padding:1rem;margin-bottom:1rem}
.name{font-size:1.05rem;font-weight:600}
.pkg,.meta{color:var(--mut);font-size:.85rem;word-break:break-all}
.log{white-space:pre-wrap;font-size:.9rem;margin:.5rem 0}
a.btn{display:block;text-align:center;background:var(--ac);color:#fff;text-decoration:none;border-radius:10px;padding:.75rem;margin-top:.75rem;font-weight:600}
details{margin-top:.75rem;font-size:.9rem}
details li{margin:.25rem 0}
.foot{color:var(--mut);font-size:.8rem;text-align:center}
`

const pageHTML = `<!doctype html>
<html lang="ja"><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="robots" content="noindex">
<title>アプリ一覧</title>
<style>
` + pageCSS + `</style></head><body><main>
<h1>アプリ一覧</h1>
{{range .Apps}}
<section class="app">
  <div class="name">{{.Latest.Label}} <span style="font-weight:400">{{.Latest.VersionName}}</span></div>
  <div class="pkg">{{.Latest.Package}} · versionCode {{.Latest.VersionCode}}</div>
  <div class="meta">{{fmtTime .Latest.UploadedAt}} · {{fmtSize .Latest.Size}}</div>
  {{if .Latest.Changelog}}<div class="log">{{.Latest.Changelog}}</div>{{end}}
  <a class="btn" href="{{.LatestURL}}">ダウンロード</a>
  <div class="meta" style="margin-top:.5rem">SHA-256: {{.Latest.SHA256}}</div>
  {{if .Older}}{{$urls := .OlderURLs}}
  <details><summary>以前のバージョン</summary><ul>
  {{range .Older}}<li><a href="{{index $urls .VersionCode}}">{{.VersionName}} ({{.VersionCode}})</a> <span class="meta">{{fmtTime .UploadedAt}}</span></li>{{end}}
  </ul><div class="meta">古い版を入れるには、先にアンインストールが必要です（アプリ内データは消えます）。</div></details>
  {{end}}
</section>
{{else}}
<p>まだアプリがありません。</p>
{{end}}
{{if .Hub}}<p class="foot"><a href="{{.Hub}}">この端末を設定同期に登録する（ハブアプリが必要）</a></p>{{end}}
<p class="foot">リンクはこのページを開いてから {{.TTL}} 有効です。期限が切れたら再読み込みしてください。</p>
</main></body></html>`
