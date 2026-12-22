package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"testing"
	"time"
)

const syncApp = "net.example.viewer"

func (e *testEnv) api(method, path, token string, body any) *http.Response {
	e.t.Helper()
	b, _ := json.Marshal(body)
	req, _ := http.NewRequest(method, e.ts.URL+path, bytes.NewReader(b))
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		e.t.Fatal(err)
	}
	return resp
}

// adminReq は管理画面へのリクエスト。リダイレクトは追わない。
func (e *testEnv) adminReq(method, path, pw string, form url.Values, hdr ...string) *http.Response {
	e.t.Helper()
	req, _ := http.NewRequest(method, e.ts.URL+path, strings.NewReader(form.Encode()))
	if pw != "" {
		req.SetBasicAuth("admin", pw)
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	for i := 0; i+1 < len(hdr); i += 2 {
		req.Header.Set(hdr[i], hdr[i+1])
	}
	c := &http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	resp, err := c.Do(req)
	if err != nil {
		e.t.Fatal(err)
	}
	return resp
}

func (e *testEnv) issueCode() string {
	e.t.Helper()
	body := wantStatus(e.t, e.adminReq("POST", "/admin/enroll-code", testAdminToken, nil), 200)
	m := regexp.MustCompile(`class="code">(\d{4}) (\d{4})<`).FindStringSubmatch(body)
	if m == nil {
		e.t.Fatalf("no code in page:\n%s", body)
	}
	return m[1] + m[2]
}

func (e *testEnv) enrollDevice(name string) (id, token string) {
	e.t.Helper()
	body := wantStatus(e.t, e.api("POST", "/api/devices/enroll", "", map[string]string{"code": e.issueCode(), "name": name}), 201)
	var r struct{ DeviceID, Token string }
	if err := json.Unmarshal([]byte(body), &r); err != nil || r.Token == "" || r.DeviceID == "" {
		e.t.Fatalf("enroll response: %v %s", err, body)
	}
	return r.DeviceID, r.Token
}

func ch(key, value string, base int64) syncChange {
	return syncChange{App: syncApp, Schema: 1, Key: key, Value: json.RawMessage(value), BaseRev: base}
}

func (e *testEnv) syncOK(token string, since int64, changes ...syncChange) syncResponse {
	e.t.Helper()
	body := wantStatus(e.t, e.api("POST", "/api/sync", token, map[string]any{"since": since, "changes": changes}), 200)
	var r syncResponse
	if err := json.Unmarshal([]byte(body), &r); err != nil {
		e.t.Fatal(err)
	}
	return r
}

func values(r syncResponse) map[string]string {
	m := map[string]string{}
	for _, x := range r.Entries {
		m[x.Key] = string(x.Value)
	}
	return m
}

func wantValues(t *testing.T, r syncResponse, want map[string]string) {
	t.Helper()
	if got := values(r); fmt.Sprint(got) != fmt.Sprint(want) {
		t.Errorf("entries = %v, want %v", got, want)
	}
}

// ---- 端末の登録 ----

func TestEnrollCodeIsSingleUse(t *testing.T) {
	e := newEnv(t, nil)
	code := e.issueCode()
	req := map[string]string{"code": code, "name": "Pixel 7"}
	wantStatus(t, e.api("POST", "/api/devices/enroll", "", req), 201)
	wantStatus(t, e.api("POST", "/api/devices/enroll", "", req), 403)
}

func TestEnrollCodeReplacedByNewOne(t *testing.T) {
	e := newEnv(t, nil)
	old := e.issueCode()
	cur := e.issueCode()
	if old == cur {
		t.Skip("same code by chance")
	}
	wantStatus(t, e.api("POST", "/api/devices/enroll", "", map[string]string{"code": old, "name": "a"}), 403)
	wantStatus(t, e.api("POST", "/api/devices/enroll", "", map[string]string{"code": cur, "name": "a"}), 201)
}

func TestEnrollmentExpiryAndAttempts(t *testing.T) {
	now := time.Now()
	var en enrollment
	if en.use("", now) {
		t.Error("empty code accepted before any issue")
	}
	code, exp, _ := en.issue(now)
	if en.use(code, exp) {
		t.Error("code accepted at expiry")
	}
	code, _, _ = en.issue(now)
	wrong := "x"
	for range enrollMaxAttempts - 1 {
		en.use(wrong, now)
	}
	if !en.use(code, now) {
		t.Error("code rejected before the attempt limit")
	}
	code, _, _ = en.issue(now)
	for range enrollMaxAttempts {
		en.use(wrong, now)
	}
	if en.use(code, now) {
		t.Error("code still valid after too many attempts")
	}
}

func TestEnrollBadNameKeepsCode(t *testing.T) {
	e := newEnv(t, nil)
	code := e.issueCode()
	for _, name := range []string{"", "  ", strings.Repeat("a", maxNameBytes+1)} {
		wantStatus(t, e.api("POST", "/api/devices/enroll", "", map[string]string{"code": code, "name": name}), 400)
	}
	wantStatus(t, e.api("POST", "/api/devices/enroll", "", map[string]string{"code": code, "name": "ok"}), 201)
}

// ---- 同期 ----

func TestSyncBetweenDevices(t *testing.T) {
	e := newEnv(t, nil)
	_, a := e.enrollDevice("A")
	_, b := e.enrollDevice("B")

	ra := e.syncOK(a, 0, ch("fontSize", "18", 0), ch("theme", `"dark"`, 0))
	if len(ra.Conflicts)+len(ra.Rejected) != 0 {
		t.Fatalf("first push: %+v", ra)
	}
	rb := e.syncOK(b, 0)
	wantValues(t, rb, map[string]string{"fontSize": "18", "theme": `"dark"`})

	// 差分だけが返る
	rb2 := e.syncOK(b, rb.Rev, ch("fontSize", "20", revOf(t, rb, "fontSize")))
	wantValues(t, rb2, map[string]string{"fontSize": "20"})
	wantValues(t, e.syncOK(a, ra.Rev), map[string]string{"fontSize": "20"})
	wantValues(t, e.syncOK(a, rb2.Rev), map[string]string{})
}

func revOf(t *testing.T, r syncResponse, key string) int64 {
	t.Helper()
	for _, x := range r.Entries {
		if x.Key == key {
			return x.Rev
		}
	}
	t.Fatalf("no %s in %+v", key, r)
	return 0
}

func TestSyncConflictKeepsServerValue(t *testing.T) {
	e := newEnv(t, nil)
	_, a := e.enrollDevice("A")
	_, b := e.enrollDevice("B")
	first := e.syncOK(a, 0, ch("k", "1", 0))
	base := revOf(t, first, "k")
	second := e.syncOK(b, first.Rev, ch("k", "2", base))

	// A は古い rev をもとに変えた。since が最新でも、今の値を返す
	r := e.syncOK(a, second.Rev, ch("k", "3", base), ch("other", "1", 0))
	if len(r.Conflicts) != 1 || r.Conflicts[0].Key != "k" {
		t.Errorf("conflicts = %+v", r.Conflicts)
	}
	wantValues(t, r, map[string]string{"k": "2", "other": "1"}) // 衝突は他のキーに影響しない
}

// 後から加わった端末の値で、既にある値を上書きしない。
func TestSyncNewDeviceDoesNotOverwrite(t *testing.T) {
	e := newEnv(t, nil)
	_, a := e.enrollDevice("A")
	_, b := e.enrollDevice("B")
	e.syncOK(a, 0, ch("k", "18", 0))
	r := e.syncOK(b, 0, ch("k", "16", 0))
	wantValues(t, r, map[string]string{"k": "18"})
	if len(r.Conflicts) != 1 {
		t.Errorf("conflicts = %+v", r.Conflicts)
	}
}

// 応答が届かずに送り直しても、衝突にも新しい rev にもならない。
func TestSyncRetryIsIdempotent(t *testing.T) {
	e := newEnv(t, nil)
	_, a := e.enrollDevice("A")
	r1 := e.syncOK(a, 0, ch("k", `{"x":1,"y":[2]}`, 0))
	r2 := e.syncOK(a, 0, ch("k", `{ "y":[2], "x":1 }`, 0))
	if len(r2.Conflicts) != 0 || r2.Rev != r1.Rev {
		t.Errorf("retry: %+v after %+v", r2, r1)
	}
}

func TestSyncSchemasAreSeparate(t *testing.T) {
	e := newEnv(t, nil)
	_, a := e.enrollDevice("A")
	c2 := ch("k", `"two"`, 0)
	c2.Schema = 2
	r := e.syncOK(a, 0, ch("k", "1", 0), c2)
	if len(r.Entries) != 2 || len(r.Conflicts) != 0 {
		t.Errorf("schemas are mixed: %+v", r)
	}
}

func TestSyncRejectsBadChangesIndividually(t *testing.T) {
	e := newEnv(t, nil)
	_, a := e.enrollDevice("A")
	badApp, badSchema := ch("k", "1", 0), ch("k", "1", 0)
	badApp.App, badSchema.Schema = "../etc", 0
	noValue := map[string]any{"app": syncApp, "schemaVersion": 1, "key": "nv"}
	big := ch("big", `"`+strings.Repeat("a", maxValueBytes)+`"`, 0)
	body := wantStatus(t, e.api("POST", "/api/sync", a, map[string]any{"changes": []any{
		badApp, badSchema, ch("", "1", 0), ch(strings.Repeat("k", maxKeyBytes+1), "1", 0), noValue, big, ch("null", "null", 0), ch("ok", "1", 0),
	}}), 200)
	var r syncResponse
	json.Unmarshal([]byte(body), &r)
	if len(r.Rejected) != 6 {
		t.Errorf("rejected = %+v", r.Rejected)
	}
	wantValues(t, r, map[string]string{"null": "null", "ok": "1"})
}

func TestSyncFullResendWhenServerIsOlder(t *testing.T) {
	e := newEnv(t, nil)
	_, a := e.enrollDevice("A")
	e.syncOK(a, 0, ch("k", "1", 0))
	wantValues(t, e.syncOK(a, 9999), map[string]string{"k": "1"})
}

func TestSyncAuthAndRevoke(t *testing.T) {
	e := newEnv(t, nil)
	id, a := e.enrollDevice("A")
	_, b := e.enrollDevice("B")
	for _, tok := range []string{"", "wrong", testUploadToken, testAdminToken, hashToken(a)} {
		wantStatus(t, e.api("POST", "/api/sync", tok, map[string]any{}), 401)
		wantStatus(t, e.api("GET", "/api/releases", tok, nil), 401)
	}
	wantStatus(t, e.adminReq("POST", "/admin/revoke", testAdminToken, url.Values{"id": {id}}), 303)
	wantStatus(t, e.api("POST", "/api/sync", a, map[string]any{}), 401)
	wantStatus(t, e.api("GET", "/api/releases", a, nil), 401)
	wantStatus(t, e.api("POST", "/api/sync", b, map[string]any{}), 200)
}

func TestSyncBadBody(t *testing.T) {
	e := newEnv(t, nil)
	_, a := e.enrollDevice("A")
	wantStatus(t, e.api("POST", "/api/sync", a, "not an object"), 400)
	wantStatus(t, e.api("POST", "/api/sync", a, map[string]string{"x": strings.Repeat("a", maxSyncBody)}), 413)
}

func TestSyncConcurrentChangesToOneKey(t *testing.T) {
	e := newEnv(t, nil)
	_, a := e.enrollDevice("A")
	var wg sync.WaitGroup
	won := make(chan struct{}, 20)
	for i := range 20 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if r := e.syncOK(a, 0, ch("k", fmt.Sprint(i), 0)); len(r.Conflicts) == 0 {
				won <- struct{}{}
			}
		}()
	}
	wg.Wait()
	if len(won) != 1 {
		t.Errorf("%d writers won, want 1", len(won))
	}
}

// ---- 保存 ----

func TestSyncStoreSurvivesRestart(t *testing.T) {
	e := newEnv(t, nil)
	_, a := e.enrollDevice("A")
	r := e.syncOK(a, 0, ch("k", `{"x":[1,null]}`, 0))

	path := filepath.Join(e.s.cfg.DataDir, "sync.json")
	fi, err := os.Stat(path)
	if err != nil || fi.Mode().Perm() != 0o600 {
		t.Errorf("sync.json: %v %v", fi.Mode(), err)
	}
	b, _ := os.ReadFile(path)
	if strings.Contains(string(b), a) {
		t.Error("device token is stored in clear")
	}
	st, err := openSyncStore(path)
	if err != nil {
		t.Fatal(err)
	}
	e.s.sync = st
	r2 := e.syncOK(a, 0)
	if r2.Rev != r.Rev || !sameJSON(r2.Entries[0].Value, json.RawMessage(`{"x":[1,null]}`)) {
		t.Errorf("after restart: %+v", r2)
	}
	if left, _ := filepath.Glob(filepath.Join(e.s.cfg.DataDir, ".tmp-*")); len(left) != 0 {
		t.Errorf("temp files left: %v", left)
	}
}

func TestSyncStoreCorruptFileStopsStartup(t *testing.T) {
	p := filepath.Join(t.TempDir(), "sync.json")
	os.WriteFile(p, []byte(`{"rev":1,`), 0o600)
	if _, err := openSyncStore(p); err == nil {
		t.Error("corrupt file accepted")
	}
	if b, _ := os.ReadFile(p); string(b) != `{"rev":1,` {
		t.Error("corrupt file was modified")
	}
}

func TestSyncSaveFailureChangesNothing(t *testing.T) {
	e := newEnv(t, nil)
	_, a := e.enrollDevice("A")
	r := e.syncOK(a, 0, ch("k", "1", 0))
	good := e.s.sync.path
	e.s.sync.path = filepath.Join(e.s.cfg.DataDir, "missing", "sync.json")
	wantStatus(t, e.api("POST", "/api/sync", a, map[string]any{"changes": []syncChange{ch("k", "2", r.Rev)}}), 500)
	e.s.sync.path = good
	wantValues(t, e.syncOK(a, 0), map[string]string{"k": "1"})
}

// ---- 最新版・管理画面 ----

func TestReleases(t *testing.T) {
	e := newEnv(t, nil)
	_, a := e.enrollDevice("A")
	e.uploadOK(1, fakeAPK(100))
	e.uploadOK(2, fakeAPK(200))
	var r struct{ Releases []release }
	json.Unmarshal([]byte(wantStatus(t, e.api("GET", "/api/releases", a, nil), 200)), &r)
	if len(r.Releases) != 1 || r.Releases[0].VersionCode != 2 || r.Releases[0].Package != testPkg {
		t.Fatalf("releases = %+v", r.Releases)
	}
	if got := wantStatus(t, e.get(r.Releases[0].DownloadURL), 200); len(got) != 200 {
		t.Errorf("downloaded %d bytes", len(got))
	}
}

func TestAdminAuthAndOrigin(t *testing.T) {
	e := newEnv(t, nil)
	for _, pw := range []string{"", "wrong", testViewToken} {
		wantStatus(t, e.adminReq("GET", "/admin/", pw, nil), 401)
		wantStatus(t, e.adminReq("POST", "/admin/enroll-code", pw, nil), 401)
		wantStatus(t, e.adminReq("POST", "/admin/revoke", pw, nil), 401)
	}
	post := func(want int, hdr ...string) {
		t.Helper()
		wantStatus(t, e.adminReq("POST", "/admin/enroll-code", testAdminToken, nil, hdr...), want)
	}
	post(403, "Origin", "https://evil.example")
	post(403, "Origin", "null")
	post(403, "Sec-Fetch-Site", "cross-site")
	post(403, "Sec-Fetch-Site", "same-site")
	post(200, "Origin", e.ts.URL)
	post(200, "Sec-Fetch-Site", "same-origin")
}

func TestAdminPageShowsDevices(t *testing.T) {
	e := newEnv(t, nil)
	_, a := e.enrollDevice(`<b>台所</b>`)
	e.uploadOK(3, fakeAPK(100))
	wantStatus(t, e.api("POST", "/api/sync", a, map[string]any{"installed": map[string]int64{testPkg: 2}}), 200)
	body := wantStatus(t, e.adminReq("GET", "/admin/", testAdminToken, nil), 200)
	for _, want := range []string{"&lt;b&gt;台所", "縦書きビューア：2", "最新は 3"} {
		if !strings.Contains(body, want) {
			t.Errorf("admin page lacks %q", want)
		}
	}
}

func TestSyncDisabledWithoutAdminToken(t *testing.T) {
	e := newEnv(t, func(c *config) { c.AdminToken = "" })
	wantStatus(t, e.adminReq("GET", "/admin/", "", nil), 404)
	wantStatus(t, e.api("POST", "/api/devices/enroll", "", map[string]string{}), 404)
	wantStatus(t, e.api("POST", "/api/sync", "", map[string]string{}), 404)
	if strings.Contains(wantStatus(t, e.get(e.ts.URL+"/v/"+testViewToken+"/"), 200), "apppt-hub") {
		t.Error("hub link shown although sync is disabled")
	}
}

func TestIndexHasHubLink(t *testing.T) {
	e := newEnv(t, nil)
	body := wantStatus(t, e.get(e.ts.URL+"/v/"+testViewToken+"/"), 200)
	if !strings.Contains(body, `href="apppt-hub://enroll?server=`+url.QueryEscape(e.ts.URL)+`"`) {
		t.Errorf("no hub link:\n%s", body)
	}
}

func TestSyncSecretsNotLeaked(t *testing.T) {
	var logBuf bytes.Buffer
	log.SetOutput(&logBuf)
	t.Cleanup(func() { log.SetOutput(os.Stderr) })
	e := newEnv(t, nil)
	code := e.issueCode()
	var r struct{ Token string }
	json.Unmarshal([]byte(readAll(e.api("POST", "/api/devices/enroll", "", map[string]string{"code": code, "name": "A"}))), &r)
	resp := e.syncOK(r.Token, 0, ch("k", `"private-value"`, 0))
	page := wantStatus(t, e.adminReq("GET", "/admin/", testAdminToken, nil), 200)
	for where, s := range map[string]string{"log": logBuf.String(), "sync response": fmt.Sprint(resp), "admin page": page} {
		for name, v := range map[string]string{"device token": r.Token, "token hash": hashToken(r.Token), "ADMIN_TOKEN": testAdminToken, "enroll code": code} {
			if strings.Contains(s, v) {
				t.Errorf("%s contains %s", where, name)
			}
		}
	}
	if strings.Contains(logBuf.String(), "private-value") {
		t.Error("log contains a setting value")
	}
}

func readAll(r *http.Response) string {
	defer r.Body.Close()
	b, _ := io.ReadAll(r.Body)
	return string(b)
}
