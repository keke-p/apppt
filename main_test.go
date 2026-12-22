package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"
)

const (
	testSigningKey  = "signing-key-0123456789abcdef0123456789"
	testUploadToken = "uploadtoken-0123456789abcdef"
	testViewToken   = "viewtoken-0123456789abcdefgh"
	testNtfyToken   = "tk_ntfytoken0123456789"
	testAdminToken  = "admintoken-0123456789abcdef"
	testPkg         = "net.example.viewer"
)

// ---- テスト用の部品 ----

// fakeNtfy は ntfy の代わりに発行リクエストを記録する。
type fakeNtfy struct {
	*httptest.Server
	mu     sync.Mutex
	status int
	msgs   []map[string]any
	auths  []string
}

func newFakeNtfy(t *testing.T) *fakeNtfy {
	t.Helper()
	f := &fakeNtfy{status: http.StatusOK}
	f.Server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var m map[string]any
		if err := json.NewDecoder(r.Body).Decode(&m); err != nil {
			t.Errorf("ntfy: bad json: %v", err)
		}
		f.mu.Lock()
		f.msgs = append(f.msgs, m)
		f.auths = append(f.auths, r.Header.Get("Authorization"))
		st := f.status
		f.mu.Unlock()
		w.WriteHeader(st)
		if st != http.StatusOK {
			io.WriteString(w, `{"error":"forbidden"}`)
		}
	}))
	t.Cleanup(f.Close)
	return f
}

func (f *fakeNtfy) messages() []map[string]any {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]map[string]any(nil), f.msgs...)
}

type testEnv struct {
	t    *testing.T
	s    *server
	ts   *httptest.Server
	ntfy *fakeNtfy
}

// newEnv は一時ディレクトリを DATA_DIR にしたサーバーを立てる。mod で設定を変えられる。
func newEnv(t *testing.T, mod func(*config)) *testEnv {
	t.Helper()
	e := &testEnv{t: t, ntfy: newFakeNtfy(t)}
	cfg := config{
		DataDir:      t.TempDir(),
		SigningKey:   []byte(testSigningKey),
		UploadToken:  testUploadToken,
		ViewToken:    testViewToken,
		AdminToken:   testAdminToken,
		LinkTTL:      72 * time.Hour,
		PageLinkTTL:  time.Hour,
		NtfyURL:      e.ntfy.URL,
		NtfyToken:    testNtfyToken,
		DefaultTopic: "apps-all",
		MaxUploadMB:  300,
		KeepVersions: 5,
	}
	if mod != nil {
		mod(&cfg)
	}
	if err := os.MkdirAll(filepath.Join(cfg.DataDir, "apps"), 0o755); err != nil {
		t.Fatal(err)
	}
	// PublicBaseURL はテストサーバーのアドレスにしたいので、先にサーバーを立ててから埋める。
	var err error
	if e.s, err = newServer(cfg); err != nil {
		t.Fatal(err)
	}
	e.ts = httptest.NewServer(logRequests(e.s.routes()))
	t.Cleanup(e.ts.Close)
	e.s.cfg.PublicBaseURL = e.ts.URL
	return e
}

func fakeAPK(n int) []byte {
	b := make([]byte, n)
	copy(b, "PK\x03\x04")
	for i := 4; i < n; i++ {
		b[i] = byte(i * 7)
	}
	return b
}

type form map[string]string

func baseForm(code int64) form {
	return form{
		"package":     testPkg,
		"versionCode": strconv.FormatInt(code, 10),
		"versionName": fmt.Sprintf("1.%d.0", code),
		"label":       "縦書きビューア",
		"changelog":   "- ルビ表示を修正",
	}
}

// upload は multipart でアップロードする。apk が nil なら apk フィールドを付けない。
func (e *testEnv) upload(token string, f form, apk []byte) *http.Response {
	e.t.Helper()
	var buf bytes.Buffer
	mw := multipart.NewWriter(&buf)
	for k, v := range f {
		mw.WriteField(k, v)
	}
	if apk != nil {
		fw, _ := mw.CreateFormFile("apk", "app-release.apk")
		fw.Write(apk)
	}
	mw.Close()
	req, _ := http.NewRequest(http.MethodPost, e.ts.URL+"/api/upload", &buf)
	req.Header.Set("Content-Type", mw.FormDataContentType())
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		e.t.Fatal(err)
	}
	return resp
}

func (e *testEnv) uploadOK(code int64, apk []byte) uploadResult {
	e.t.Helper()
	resp := e.upload(testUploadToken, baseForm(code), apk)
	body := readBody(e.t, resp)
	if resp.StatusCode != http.StatusCreated {
		e.t.Fatalf("upload %d: status %d: %s", code, resp.StatusCode, body)
	}
	var res uploadResult
	if err := json.Unmarshal([]byte(body), &res); err != nil {
		e.t.Fatal(err)
	}
	return res
}

func (e *testEnv) get(u string, hdr ...string) *http.Response {
	e.t.Helper()
	req, _ := http.NewRequest(http.MethodGet, u, nil)
	for i := 0; i+1 < len(hdr); i += 2 {
		req.Header.Set(hdr[i], hdr[i+1])
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		e.t.Fatal(err)
	}
	return resp
}

// dlURL はテストから任意の値で署名 URL を組み立てる。
func (e *testEnv) dlURL(pkg string, code, exp int64, sig string) string {
	q := url.Values{"exp": {strconv.FormatInt(exp, 10)}, "sig": {sig}}
	return fmt.Sprintf("%s/dl/%s/%d?%s", e.ts.URL, pkg, code, q.Encode())
}

func readBody(t *testing.T, resp *http.Response) string {
	t.Helper()
	defer resp.Body.Close()
	b, err := io.ReadAll(resp.Body)
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

func wantStatus(t *testing.T, resp *http.Response, want int) string {
	t.Helper()
	body := readBody(t, resp)
	if resp.StatusCode != want {
		t.Fatalf("status = %d, want %d; body: %s", resp.StatusCode, want, body)
	}
	return body
}

func (e *testEnv) versionDirs(pkg string) []string {
	e.t.Helper()
	entries, err := os.ReadDir(filepath.Join(e.s.cfg.DataDir, "apps", pkg))
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil {
		e.t.Fatal(err)
	}
	var names []string
	for _, en := range entries {
		names = append(names, en.Name())
	}
	return names
}

// ---- アップロード ----

func TestUploadSuccess(t *testing.T) {
	e := newEnv(t, nil)
	apk := fakeAPK(4096)
	res := e.uploadOK(3, apk)

	sum := sha256.Sum256(apk)
	if res.SHA256 != hex.EncodeToString(sum[:]) || res.Size != int64(len(apk)) {
		t.Errorf("sha256/size = %s/%d", res.SHA256, res.Size)
	}
	if res.Package != testPkg || res.VersionCode != 3 || res.VersionName != "1.3.0" {
		t.Errorf("result = %+v", res)
	}
	if !strings.HasPrefix(res.DownloadURL, e.ts.URL+"/dl/"+testPkg+"/3?") {
		t.Errorf("downloadUrl = %s", res.DownloadURL)
	}
	if len(res.Notified) != 1 || res.Notified[0] != "apps-all" || res.NotifyError != "" {
		t.Errorf("notified = %v, err = %q", res.Notified, res.NotifyError)
	}

	dir := filepath.Join(e.s.cfg.DataDir, "apps", testPkg, "3")
	got, err := os.ReadFile(filepath.Join(dir, "app.apk"))
	if err != nil || !bytes.Equal(got, apk) {
		t.Fatalf("stored apk differs: %v", err)
	}
	m, err := readMeta(dir)
	if err != nil {
		t.Fatal(err)
	}
	if m.Package != testPkg || m.Label != "縦書きビューア" || m.VersionCode != 3 || m.Changelog != "- ルビ表示を修正" ||
		m.SHA256 != res.SHA256 || m.Size != int64(len(apk)) || m.UploadedAt.IsZero() {
		t.Errorf("meta = %+v", m)
	}
}

func TestUploadLabelDefaultsToPackage(t *testing.T) {
	e := newEnv(t, nil)
	f := baseForm(1)
	delete(f, "label")
	wantStatus(t, e.upload(testUploadToken, f, fakeAPK(100)), http.StatusCreated)
	m, _ := readMeta(filepath.Join(e.s.cfg.DataDir, "apps", testPkg, "1"))
	if m.Label != testPkg {
		t.Errorf("label = %q", m.Label)
	}
}

func TestUploadAuth(t *testing.T) {
	e := newEnv(t, nil)
	for _, tok := range []string{"", "wrong-token-0123456789abcdef", testUploadToken + "x", testViewToken} {
		wantStatus(t, e.upload(tok, baseForm(1), fakeAPK(100)), http.StatusUnauthorized)
	}
	// Bearer 以外の形式も拒否する
	req, _ := http.NewRequest(http.MethodPost, e.ts.URL+"/api/upload", nil)
	req.Header.Set("Authorization", testUploadToken)
	resp, _ := http.DefaultClient.Do(req)
	wantStatus(t, resp, http.StatusUnauthorized)

	if d := e.versionDirs(testPkg); len(d) != 0 {
		t.Errorf("stored without auth: %v", d)
	}
}

// §4-1：同じ package + versionCode の再アップロードは 409
func TestUploadDuplicateVersionCode(t *testing.T) {
	e := newEnv(t, nil)
	orig := fakeAPK(200)
	e.uploadOK(5, orig)
	wantStatus(t, e.upload(testUploadToken, baseForm(5), fakeAPK(300)), http.StatusConflict)

	got, _ := os.ReadFile(filepath.Join(e.s.cfg.DataDir, "apps", testPkg, "5", "app.apk"))
	if !bytes.Equal(got, orig) {
		t.Error("original apk was overwritten")
	}
}

// §4-2：最新より小さい versionCode は 409
func TestUploadLowerVersionCode(t *testing.T) {
	e := newEnv(t, nil)
	e.uploadOK(10, fakeAPK(100))
	wantStatus(t, e.upload(testUploadToken, baseForm(9), fakeAPK(100)), http.StatusConflict)
	// 別パッケージは独立して扱う
	f := baseForm(1)
	f["package"] = "net.example.other"
	wantStatus(t, e.upload(testUploadToken, f, fakeAPK(100)), http.StatusCreated)
	// 大きい方へは進める
	e.uploadOK(11, fakeAPK(100))
}

// §5.3：入力の検証
func TestUploadValidation(t *testing.T) {
	cases := []struct {
		name string
		mod  func(form)
		apk  []byte
	}{
		{"package missing", func(f form) { delete(f, "package") }, nil},
		{"package single segment", func(f form) { f["package"] = "viewer" }, nil},
		{"package starts with digit", func(f form) { f["package"] = "1net.example" }, nil},
		{"package segment starts with digit", func(f form) { f["package"] = "net.1example" }, nil},
		{"package path traversal", func(f form) { f["package"] = "../etc.passwd" }, nil},
		{"package trailing dot", func(f form) { f["package"] = "net.example." }, nil},
		{"package hyphen", func(f form) { f["package"] = "net.ex-ample" }, nil},
		{"package too long", func(f form) { f["package"] = "net." + strings.Repeat("a", 252) }, nil},
		{"versionCode missing", func(f form) { delete(f, "versionCode") }, nil},
		{"versionCode zero", func(f form) { f["versionCode"] = "0" }, nil},
		{"versionCode negative", func(f form) { f["versionCode"] = "-1" }, nil},
		{"versionCode not a number", func(f form) { f["versionCode"] = "1.0" }, nil},
		{"versionCode overflow", func(f form) { f["versionCode"] = "9223372036854775808" }, nil},
		{"versionName missing", func(f form) { delete(f, "versionName") }, nil},
		{"versionName blank", func(f form) { f["versionName"] = "   " }, nil},
		{"versionName too long", func(f form) { f["versionName"] = strings.Repeat("a", 65) }, nil},
		{"label too long", func(f form) { f["label"] = strings.Repeat("a", 101) }, nil},
		{"changelog too long", func(f form) { f["changelog"] = strings.Repeat("a", 4001) }, nil},
		{"topic invalid char", func(f form) { f["topics"] = "apps-all,apps/dev" }, nil},
		{"topic too long", func(f form) { f["topics"] = strings.Repeat("a", 65) }, nil},
		{"topics too many", func(f form) {
			var ts []string
			for i := 0; i < 21; i++ {
				ts = append(ts, fmt.Sprintf("apps-dev-%d", i))
			}
			f["topics"] = strings.Join(ts, ",")
		}, nil},
		{"topics only commas", func(f form) { f["topics"] = " , ," }, nil},
		{"apk missing", func(form) {}, []byte{}},
		{"apk not zip", func(form) {}, []byte("MZ\x90\x00not an apk at all")},
		{"apk too short", func(form) {}, []byte("PK")},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			e := newEnv(t, nil)
			f := baseForm(1)
			c.mod(f)
			apk := c.apk
			switch {
			case apk == nil:
				apk = fakeAPK(100)
			case len(apk) == 0:
				apk = nil // apk フィールド自体を送らない
			}
			wantStatus(t, e.upload(testUploadToken, f, apk), http.StatusBadRequest)
			if n := len(e.ntfy.messages()); n != 0 {
				t.Errorf("notified %d times on invalid upload", n)
			}
			assertNoVersions(t, e)
		})
	}
}

// 境界値ちょうどは受け付ける
func TestUploadValidationBoundaries(t *testing.T) {
	e := newEnv(t, nil)
	f := baseForm(1)
	f["package"] = "a." + strings.Repeat("b", 253) // 255 バイト
	f["versionName"] = strings.Repeat("v", 64)
	f["label"] = strings.Repeat("l", 100)
	f["changelog"] = strings.Repeat("c", 4000)
	var ts []string
	for i := 0; i < 20; i++ {
		ts = append(ts, fmt.Sprintf("apps-dev-%d", i))
	}
	f["topics"] = strings.Join(ts, ",") + "," + ts[0] // 重複は1つに数える
	resp := e.upload(testUploadToken, f, fakeAPK(100))
	body := wantStatus(t, resp, http.StatusCreated)
	var res uploadResult
	json.Unmarshal([]byte(body), &res)
	if len(res.Notified) != 20 {
		t.Errorf("notified %d topics, want 20", len(res.Notified))
	}
}

func TestUploadTooLarge(t *testing.T) {
	e := newEnv(t, func(c *config) { c.MaxUploadMB = 1 })
	resp := e.upload(testUploadToken, baseForm(1), fakeAPK(1<<20+1024))
	readBody(t, resp)
	if resp.StatusCode < 400 || resp.StatusCode >= 500 {
		t.Fatalf("status = %d, want 4xx", resp.StatusCode)
	}
	assertNoVersions(t, e)
	// 上限内なら通る
	e.uploadOK(2, fakeAPK(512<<10))
}

func assertNoVersions(t *testing.T, e *testEnv) {
	t.Helper()
	appsDir := filepath.Join(e.s.cfg.DataDir, "apps")
	filepath.WalkDir(appsDir, func(p string, d os.DirEntry, err error) error {
		if err == nil && !d.IsDir() {
			t.Errorf("unexpected file left behind: %s", p)
		}
		return nil
	})
}

// ---- ダウンロード ----

func TestDownload(t *testing.T) {
	e := newEnv(t, nil)
	apk := fakeAPK(10000)
	f := baseForm(7)
	f["versionName"] = "1.4.0 beta/2"
	wantStatus(t, e.upload(testUploadToken, f, apk), http.StatusCreated)

	u := e.s.signedURL(testPkg, 7, time.Hour)
	resp := e.get(u)
	body := wantStatus(t, resp, http.StatusOK)
	if body != string(apk) {
		t.Error("body differs from uploaded apk")
	}
	if ct := resp.Header.Get("Content-Type"); ct != "application/vnd.android.package-archive" {
		t.Errorf("Content-Type = %q", ct)
	}
	if cd := resp.Header.Get("Content-Disposition"); cd != `attachment; filename="`+testPkg+`-1.4.0_beta_2-7.apk"` {
		t.Errorf("Content-Disposition = %q", cd)
	}

	// Range：途中から再開できる
	resp = e.get(u, "Range", "bytes=100-199")
	body = wantStatus(t, resp, http.StatusPartialContent)
	if body != string(apk[100:200]) {
		t.Error("range body differs")
	}
	if cr := resp.Header.Get("Content-Range"); cr != "bytes 100-199/10000" {
		t.Errorf("Content-Range = %q", cr)
	}
}

// §4-3：署名対象のどれか1つでも変えたら 403
func TestDownloadTampered(t *testing.T) {
	e := newEnv(t, nil)
	e.uploadOK(7, fakeAPK(100))
	e.uploadOK(8, fakeAPK(100))
	exp := time.Now().Add(time.Hour).Unix()
	sig := e.s.sign(testPkg, 7, exp)
	wantStatus(t, e.get(e.dlURL(testPkg, 7, exp, sig)), http.StatusOK)

	flip := []byte(sig)
	if flip[0] == 'A' {
		flip[0] = 'B'
	} else {
		flip[0] = 'A'
	}
	cases := map[string]string{
		"package":     e.dlURL("net.example.other", 7, exp, sig),
		"versionCode": e.dlURL(testPkg, 8, exp, sig),
		"exp":         e.dlURL(testPkg, 7, exp+1, sig),
		"sig":         e.dlURL(testPkg, 7, exp, string(flip)),
		"sig empty":   e.dlURL(testPkg, 7, exp, ""),
		"sig missing": fmt.Sprintf("%s/dl/%s/7?exp=%d", e.ts.URL, testPkg, exp),
		"exp missing": fmt.Sprintf("%s/dl/%s/7?sig=%s", e.ts.URL, testPkg, sig),
	}
	for name, u := range cases {
		t.Run(name, func(t *testing.T) {
			wantStatus(t, e.get(u), http.StatusForbidden)
		})
	}
}

// §4-4：正しい署名で期限切れなら 410。署名が誤っていれば期限切れでも 403
func TestDownloadExpired(t *testing.T) {
	e := newEnv(t, nil)
	e.uploadOK(1, fakeAPK(100))
	exp := time.Now().Add(-time.Minute).Unix()
	body := wantStatus(t, e.get(e.dlURL(testPkg, 1, exp, e.s.sign(testPkg, 1, exp))), http.StatusGone)
	if strings.Contains(body, testViewToken) || strings.Contains(body, "/v/") {
		t.Error("expired page must not link to the index (VIEW_TOKEN leak)")
	}
	wantStatus(t, e.get(e.dlURL(testPkg, 1, exp, "bogus")), http.StatusForbidden)
}

// §4-5：SIGNING_KEY を変えると発行済み URL はすべて無効
func TestDownloadAfterKeyRotation(t *testing.T) {
	e := newEnv(t, nil)
	res := e.uploadOK(1, fakeAPK(100))
	wantStatus(t, e.get(res.DownloadURL), http.StatusOK)
	e.s.cfg.SigningKey = []byte("another-signing-key-0123456789abcdef")
	wantStatus(t, e.get(res.DownloadURL), http.StatusForbidden)
	wantStatus(t, e.get(e.s.signedURL(testPkg, 1, time.Hour)), http.StatusOK)
}

func TestDownloadNotFound(t *testing.T) {
	e := newEnv(t, nil)
	// 署名は正しいが版が存在しない
	wantStatus(t, e.get(e.s.signedURL(testPkg, 99, time.Hour)), http.StatusNotFound)
	// パスの形式が不正
	wantStatus(t, e.get(e.ts.URL+"/dl/viewer/1?exp=1&sig=x"), http.StatusNotFound)
	wantStatus(t, e.get(e.ts.URL+"/dl/"+testPkg+"/0?exp=1&sig=x"), http.StatusNotFound)
	wantStatus(t, e.get(e.ts.URL+"/dl/"+testPkg+"/abc?exp=1&sig=x"), http.StatusNotFound)
}

// ---- 古い版の削除 ----

func TestPrune(t *testing.T) {
	e := newEnv(t, func(c *config) { c.KeepVersions = 2 })
	e.uploadOK(1, fakeAPK(100))
	e.uploadOK(2, fakeAPK(100))
	res := e.uploadOK(3, fakeAPK(100))
	if len(res.Pruned) != 1 || res.Pruned[0] != 1 {
		t.Errorf("pruned = %v, want [1]", res.Pruned)
	}
	if d := e.versionDirs(testPkg); strings.Join(d, ",") != "2,3" {
		t.Errorf("dirs = %v", d)
	}
	// 削除された版の URL は 404
	wantStatus(t, e.get(e.s.signedURL(testPkg, 1, time.Hour)), http.StatusNotFound)
}

func TestPruneUnlimited(t *testing.T) {
	e := newEnv(t, func(c *config) { c.KeepVersions = 0 })
	for i := int64(1); i <= 7; i++ {
		if res := e.uploadOK(i, fakeAPK(100)); len(res.Pruned) != 0 {
			t.Fatalf("pruned %v with KEEP_VERSIONS=0", res.Pruned)
		}
	}
	if n := len(e.versionDirs(testPkg)); n != 7 {
		t.Errorf("versions = %d", n)
	}
}

// ---- §4-8：原子的な書き込み ----

// 書き込み途中の一時ディレクトリ（. で始まる）は、一覧・最新判定・重複判定の対象にしない。
func TestTempDirIgnored(t *testing.T) {
	e := newEnv(t, nil)
	e.uploadOK(1, fakeAPK(100))

	// 書き込み途中を再現：版 50 の meta.json まで書けたが rename 前
	tmp := filepath.Join(e.s.cfg.DataDir, "apps", testPkg, ".upload-123")
	os.MkdirAll(tmp, 0o755)
	os.WriteFile(filepath.Join(tmp, "app.apk"), fakeAPK(100), 0o644)
	mj, _ := json.Marshal(meta{Package: testPkg, Label: "途中の版", VersionCode: 50, VersionName: "half-written"})
	os.WriteFile(filepath.Join(tmp, "meta.json"), mj, 0o644)

	if m, _ := e.s.latest(testPkg); m.VersionCode != 1 {
		t.Errorf("latest = %d, temp dir was counted", m.VersionCode)
	}
	body := wantStatus(t, e.get(e.ts.URL+"/v/"+testViewToken+"/"), http.StatusOK)
	if strings.Contains(body, "half-written") || strings.Contains(body, "途中の版") {
		t.Error("index lists a half-written version")
	}
	// 一時領域の版より小さくても、正式な最新より大きければ受け付ける
	e.uploadOK(2, fakeAPK(100))
}

// 失敗したアップロードは一時ディレクトリを残さず、版も増やさない。
func TestFailedUploadLeavesNothing(t *testing.T) {
	e := newEnv(t, nil)
	e.uploadOK(1, fakeAPK(100))
	wantStatus(t, e.upload(testUploadToken, baseForm(2), []byte("not a zip file")), http.StatusBadRequest)
	if d := e.versionDirs(testPkg); strings.Join(d, ",") != "1" {
		t.Errorf("dirs = %v", d)
	}
}

// 成功したアップロードは一時ディレクトリを残さない。
func TestSuccessfulUploadCleansTemp(t *testing.T) {
	e := newEnv(t, nil)
	e.uploadOK(1, fakeAPK(100))
	e.uploadOK(2, fakeAPK(100))
	for _, d := range e.versionDirs(testPkg) {
		if strings.HasPrefix(d, ".") {
			t.Errorf("temp dir left: %s", d)
		}
	}
}

// 並行アップロードでも、同じ versionCode は1件だけ成功する。
func TestConcurrentSameVersion(t *testing.T) {
	e := newEnv(t, nil)
	const n = 8
	codes := make(chan int, n)
	var wg sync.WaitGroup
	for i := 0; i < n; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			resp := e.upload(testUploadToken, baseForm(3), fakeAPK(50000))
			readBody(t, resp)
			codes <- resp.StatusCode
		}()
	}
	wg.Wait()
	close(codes)
	created := 0
	for c := range codes {
		switch c {
		case http.StatusCreated:
			created++
		case http.StatusConflict:
		default:
			t.Errorf("unexpected status %d", c)
		}
	}
	if created != 1 {
		t.Errorf("created = %d, want 1", created)
	}
}

// ---- 通知 ----

func TestNotifyPayload(t *testing.T) {
	e := newEnv(t, nil)
	f := baseForm(4)
	f["topics"] = "apps-dev-pixel7, apps-all"
	resp := e.upload(testUploadToken, f, fakeAPK(100))
	body := wantStatus(t, resp, http.StatusCreated)
	var res uploadResult
	json.Unmarshal([]byte(body), &res)

	msgs := e.ntfy.messages()
	if len(msgs) != 2 {
		t.Fatalf("ntfy got %d messages", len(msgs))
	}
	if msgs[0]["topic"] != "apps-dev-pixel7" || msgs[1]["topic"] != "apps-all" {
		t.Errorf("topics = %v, %v", msgs[0]["topic"], msgs[1]["topic"])
	}
	for _, a := range e.ntfy.auths {
		if a != "Bearer "+testNtfyToken {
			t.Errorf("ntfy auth = %q", a)
		}
	}
	m := msgs[0]
	if m["click"] != res.DownloadURL {
		t.Errorf("click = %v", m["click"])
	}
	if title, _ := m["title"].(string); !strings.Contains(title, "縦書きビューア") || !strings.Contains(title, "1.4.0") {
		t.Errorf("title = %q", title)
	}
	if msg, _ := m["message"].(string); !strings.Contains(msg, "- ルビ表示を修正") {
		t.Errorf("message = %q", msg)
	}
	if tags, _ := m["tags"].([]any); len(tags) != 1 || tags[0] != "package" {
		t.Errorf("tags = %v", m["tags"])
	}
	acts, _ := m["actions"].([]any)
	if len(acts) != 2 {
		t.Fatalf("actions = %v", m["actions"])
	}
	a0, _ := acts[0].(map[string]any)
	a1, _ := acts[1].(map[string]any)
	if a0["action"] != "view" || a0["url"] != res.DownloadURL || a1["action"] != "view" || a1["url"] != e.ts.URL+"/v/"+testViewToken+"/" {
		t.Errorf("actions = %v", acts)
	}
	// 通知のリンクで実際にダウンロードできる
	wantStatus(t, e.get(res.DownloadURL), http.StatusOK)
}

func TestNotifyTimeIsJST(t *testing.T) {
	e := newEnv(t, nil)
	e.uploadOK(1, fakeAPK(100))
	msg, _ := e.ntfy.messages()[0]["message"].(string)
	want := time.Now().Add(e.s.cfg.LinkTTL).In(jst).Format("1/2 15:04")
	if !strings.Contains(msg, want) {
		t.Errorf("message %q does not contain JST expiry %q", msg, want)
	}
}

// §4-9：通知の失敗でアップロードを失敗させない
func TestNotifyFailureDoesNotFailUpload(t *testing.T) {
	e := newEnv(t, nil)
	e.ntfy.status = http.StatusForbidden
	res := e.uploadOK(1, fakeAPK(100))
	if res.NotifyError == "" || len(res.Notified) != 0 {
		t.Errorf("notified = %v, notifyError = %q", res.Notified, res.NotifyError)
	}
	wantStatus(t, e.get(res.DownloadURL), http.StatusOK)

	// ntfy に到達できない場合も同様
	e2 := newEnv(t, func(c *config) { c.NtfyURL = "http://127.0.0.1:1" })
	if res := e2.uploadOK(1, fakeAPK(100)); res.NotifyError == "" {
		t.Error("notifyError is empty for unreachable ntfy")
	}
}

func TestNotifyDisabled(t *testing.T) {
	e := newEnv(t, nil)
	f := baseForm(1)
	f["notify"] = "false"
	wantStatus(t, e.upload(testUploadToken, f, fakeAPK(100)), http.StatusCreated)
	if n := len(e.ntfy.messages()); n != 0 {
		t.Errorf("notified %d times with notify=false", n)
	}
	// NTFY_URL 未設定なら通知しない
	e2 := newEnv(t, func(c *config) { c.NtfyURL = "" })
	if res := e2.uploadOK(1, fakeAPK(100)); len(res.Notified) != 0 || res.NotifyError != "" {
		t.Errorf("res = %+v", res)
	}
}

// ---- §4-6：秘密値を出さない ----

func TestSecretsNotLeaked(t *testing.T) {
	var logBuf bytes.Buffer
	log.SetOutput(&logBuf)
	t.Cleanup(func() { log.SetOutput(os.Stderr) })

	e := newEnv(t, nil)
	e.ntfy.status = http.StatusForbidden // ntfy のエラー文がレスポンスに載る経路も通す
	resp := e.upload(testUploadToken, baseForm(1), fakeAPK(100))
	uploadBody := wantStatus(t, resp, http.StatusCreated)
	indexBody := wantStatus(t, e.get(e.ts.URL+"/v/"+testViewToken+"/"), http.StatusOK)
	wantStatus(t, e.upload("wrong", baseForm(2), fakeAPK(100)), http.StatusUnauthorized)

	secrets := map[string]string{"SIGNING_KEY": testSigningKey, "UPLOAD_TOKEN": testUploadToken, "VIEW_TOKEN": testViewToken, "NTFY_TOKEN": testNtfyToken, "ADMIN_TOKEN": testAdminToken}
	check := func(where, s string, allowed ...string) {
		for name, v := range secrets {
			skip := false
			for _, a := range allowed {
				skip = skip || a == name
			}
			if !skip && strings.Contains(s, v) {
				t.Errorf("%s contains %s", where, name)
			}
		}
	}
	check("upload response", uploadBody)
	check("log", logBuf.String())
	check("index page", indexBody)
	for _, m := range e.ntfy.messages() {
		check("ntfy title", fmt.Sprint(m["title"]))
		check("ntfy message", fmt.Sprint(m["message"]))
		check("ntfy click", fmt.Sprint(m["click"]))
		// 「一覧」アクションの URL には仕様（§5.6）どおり VIEW_TOKEN が入る
		check("ntfy actions", fmt.Sprint(m["actions"]), "VIEW_TOKEN")
	}
	if !strings.Contains(logBuf.String(), "GET /v/***/ 200") {
		t.Errorf("index path is not masked in log:\n%s", logBuf.String())
	}
}

// ---- 一覧ページ ----

func TestIndex(t *testing.T) {
	e := newEnv(t, nil)
	e.uploadOK(1, fakeAPK(100))
	e.uploadOK(2, fakeAPK(100))
	f := baseForm(1)
	f["package"] = "net.example.other"
	f["label"] = "<script>alert(1)</script>"
	wantStatus(t, e.upload(testUploadToken, f, fakeAPK(100)), http.StatusCreated)

	resp := e.get(e.ts.URL + "/v/" + testViewToken + "/")
	body := wantStatus(t, resp, http.StatusOK)
	if cc := resp.Header.Get("Cache-Control"); cc != "no-store" {
		t.Errorf("Cache-Control = %q", cc)
	}
	if rp := resp.Header.Get("Referrer-Policy"); rp != "no-referrer" {
		t.Errorf("Referrer-Policy = %q", rp)
	}
	for _, s := range []string{"縦書きビューア", "1.2.0", "以前のバージョン", "1.1.0 (1)", "net.example.other"} {
		if !strings.Contains(body, s) {
			t.Errorf("index missing %q", s)
		}
	}
	if strings.Contains(body, "<script>alert(1)</script>") {
		t.Error("label is not escaped")
	}
	// 一覧のリンクは有効な署名 URL
	i := strings.Index(body, `href="`+e.ts.URL+"/dl/"+testPkg+"/2?")
	if i < 0 {
		t.Fatal("latest link not found")
	}
	link := body[i+len(`href="`):]
	link = strings.ReplaceAll(link[:strings.IndexByte(link, '"')], "&amp;", "&")
	wantStatus(t, e.get(link), http.StatusOK)
}

func TestIndexEmptyAndWrongToken(t *testing.T) {
	e := newEnv(t, nil)
	body := wantStatus(t, e.get(e.ts.URL+"/v/"+testViewToken+"/"), http.StatusOK)
	if !strings.Contains(body, "まだアプリがありません") {
		t.Error("empty message missing")
	}
	for _, tok := range []string{"wrong", testViewToken + "x", testViewToken[:len(testViewToken)-1], testUploadToken} {
		wantStatus(t, e.get(e.ts.URL+"/v/"+tok+"/"), http.StatusNotFound)
	}
}

func TestHealthz(t *testing.T) {
	e := newEnv(t, nil)
	if body := wantStatus(t, e.get(e.ts.URL+"/healthz"), http.StatusOK); body != "ok\n" {
		t.Errorf("body = %q", body)
	}
}

// ---- 設定の読み込み ----

func TestLoadConfig(t *testing.T) {
	set := func(kv map[string]string) {
		for _, k := range []string{"PUBLIC_BASE_URL", "SIGNING_KEY", "UPLOAD_TOKEN", "VIEW_TOKEN", "ADMIN_TOKEN", "LINK_TTL", "PAGE_LINK_TTL", "MAX_UPLOAD_MB", "KEEP_VERSIONS", "NTFY_DEFAULT_TOPIC", "NTFY_URL"} {
			t.Setenv(k, kv[k])
		}
	}
	valid := map[string]string{
		"PUBLIC_BASE_URL": "https://apps.example.net/",
		"SIGNING_KEY":     testSigningKey,
		"UPLOAD_TOKEN":    testUploadToken,
		"VIEW_TOKEN":      testViewToken,
		"NTFY_URL":        "https://ntfy.example.net/",
	}
	set(valid)
	c, err := loadConfig()
	if err != nil {
		t.Fatal(err)
	}
	if c.PublicBaseURL != "https://apps.example.net" || c.NtfyURL != "https://ntfy.example.net" {
		t.Errorf("trailing slash not trimmed: %q %q", c.PublicBaseURL, c.NtfyURL)
	}
	if c.LinkTTL != 72*time.Hour || c.PageLinkTTL != time.Hour || c.KeepVersions != 5 || c.MaxUploadMB != 300 || c.DefaultTopic != "apps-all" || c.Listen != ":8080" || c.DataDir != "/data" {
		t.Errorf("defaults = %+v", c)
	}

	bad := map[string]map[string]string{
		"missing SIGNING_KEY": {"SIGNING_KEY": ""},
		"short SIGNING_KEY":   {"SIGNING_KEY": strings.Repeat("k", 31)},
		"short UPLOAD_TOKEN":  {"UPLOAD_TOKEN": strings.Repeat("u", 23)},
		"short VIEW_TOKEN":    {"VIEW_TOKEN": strings.Repeat("v", 23)},
		"short ADMIN_TOKEN":   {"ADMIN_TOKEN": strings.Repeat("a", 23)},
		"missing base url":    {"PUBLIC_BASE_URL": ""},
		"bad LINK_TTL":        {"LINK_TTL": "3days"},
		"bad PAGE_LINK_TTL":   {"PAGE_LINK_TTL": "x"},
		"bad MAX_UPLOAD_MB":   {"MAX_UPLOAD_MB": "big"},
		"bad KEEP_VERSIONS":   {"KEEP_VERSIONS": "five"},
		"bad default topic":   {"NTFY_DEFAULT_TOPIC": "apps/all"},
	}
	for name, over := range bad {
		t.Run(name, func(t *testing.T) {
			kv := map[string]string{}
			for k, v := range valid {
				kv[k] = v
			}
			for k, v := range over {
				kv[k] = v
			}
			set(kv)
			if _, err := loadConfig(); err == nil {
				t.Error("loadConfig accepted invalid config")
			} else if strings.Contains(err.Error(), testSigningKey) || strings.Contains(err.Error(), testUploadToken) {
				t.Error("error message leaks a secret")
			}
		})
	}
}
