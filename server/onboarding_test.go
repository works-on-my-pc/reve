package main

import (
	"encoding/json"
	"fmt"
	"image/color"
	"net/http/httptest"
	"slices"
	"testing"

	sdk "github.com/reve-llc/reve/server/reconstructv1"
)

func TestOnboarding(t *testing.T) {
	ctx := t.Context()
	db := workspaceTestDatabase(t)
	password, worker := token(), token()
	t.Setenv("REVE_RECONSTRUCTION_TOKEN", worker)
	if err := migrate(ctx, db); err != nil {
		t.Fatal(err)
	}
	if err := seed(ctx, db, password); err != nil {
		t.Fatal(err)
	}
	do := workspaceTestRequester(t, (&app{db: db, objects: &testStore{}}).handler())
	read := func(w *httptest.ResponseRecorder, dest any) {
		t.Helper()
		if err := json.Unmarshal(w.Body.Bytes(), dest); err != nil {
			t.Fatal(err, w.Body.String())
		}
	}
	login := workspaceTestSignIn(t, do, password)
	admin := login("manager@example.test")
	invite := func(email string) {
		var inv invitation
		read(do("POST", "/api/v1/invitations", map[string]string{"role": "onboarding", "email": email}, admin, nil, 201), &inv)
		do("POST", "/api/v1/invitations/accept", map[string]string{"name": "Surveyor", "password": password, "token": inv.Token}, "", nil, 204)
	}
	invite("survey@example.test")
	invite("mateo@example.test")
	specialist := login("survey@example.test")
	var access workspaceAccess
	read(do("GET", "/api/v1/workspace", nil, specialist, nil, 200), &access)
	if len(access.Properties) != 0 || !slices.Equal(access.Favorites, []string{"onboarding", "models", "chat"}) {
		t.Fatal(access)
	}
	var device deviceInvitation
	read(do("POST", "/api/v1/device-accounts", map[string]string{"name": "Visiting", "role": "onboarding"}, admin, nil, 201), &device)
	var account sessionResult
	read(do("POST", "/api/v1/native/session/invitation", map[string]string{"token": device.Token}, "", nil, 201), &account)
	for _, path := range []string{"properties", "jobs", "conversations", "finance", "booking/accounts", "inspections", "media/" + casaJob} {
		do("GET", "/api/v1/"+path, nil, specialist, nil, 404)
	}
	const base = "/api/v1/onboarding"
	const jobs = base + "/worker"
	var s onboardingAssignment
	create := surveyCommand{Profile: surveyProfile{Name: "Survey test"}, Areas: []string{"Hall", "Outside"}}
	do("POST", base, create, specialist, nil, 404)
	read(do("POST", base, create, admin, nil, 200), &s)
	path := base + "/" + s.ID
	do("GET", path, nil, specialist, nil, 404)
	act := func(actor, action, note string, status int) {
		t.Helper()
		c := surveyCommand{Action: action, Note: note, Version: s.Version, Model: s.Model, Profile: s.Profile, Specialist: access.Profiles[0].ID, Areas: create.Areas}
		reply := do("POST", path, c, actor, nil, status)
		if status == 200 {
			read(reply, &s)
		}
	}
	act(admin, "assign", "", 200)
	var notes []notification
	read(do("GET", "/api/v1/schedule-notifications", nil, specialist, nil, 200), &notes)
	if len(notes) != 1 || notes[0].RecordID != s.ID || notes[0].Kind != "onboarding" {
		t.Fatal(notes)
	}
	do("PUT", "/api/v1/notifications/"+notes[0].ID+"/read", nil, specialist, nil, 204)
	do("POST", jobs+"/claim", nil, specialist, nil, 404)
	do("GET", path, nil, account.Token, nil, 404)
	combined := login("mateo@example.test")
	var roles workspaceAccess
	read(do("GET", "/api/v1/workspace", nil, combined, nil, 200), &roles)
	if len(roles.Profiles) != 2 {
		t.Fatal(roles)
	}
	for _, p := range roles.Profiles {
		if p.Role == "onboarding" {
			h := map[string]string{"X-Reve-Context": p.ID}
			do("GET", base, nil, combined, h, 200)
			do("GET", path, nil, combined, h, 404)
			do("GET", "/api/v1/jobs", nil, combined, h, 404)
		}
	}
	act(specialist, "accept", "", 404)
	act(specialist, "submit", "", 409)
	var count int
	checkProperties := func(n int) {
		if err := db.QueryRow(ctx, "SELECT count(*) FROM properties").Scan(&count); err != nil || count != n {
			t.Fatal(count, err)
		}
	}
	checkProperties(2)
	upload := func(key, area string, c color.Color) {
		data := evidenceJPEG(t, c)
		endpoint := fmt.Sprintf("%s/captures/%s?mode=photo&area=%s&total=%d&sha256=%s&offset=", path, key, area, len(data), surveyHash(data))
		do("PUT", endpoint+"0", data[:10], specialist, nil, 200)
		do("PUT", endpoint+"0", data[:10], specialist, nil, 200)
		do("PUT", endpoint+"10", data[10:], specialist, nil, 200)
		do("PUT", endpoint+"10", data[10:], specialist, nil, 200)
		do("GET", path+"/captures/"+key, nil, account.Token, nil, 404)
		read(do("GET", path, nil, specialist, nil, 200), &s)
		if s.Opened || s.CanSubmit || s.Model != "" || s.Profile.Confirmed {
			t.Fatal("stale model", s)
		}
	}
	claim := func() sdk.Job {
		var j sdk.Job
		read(do("POST", jobs+"/claim", nil, worker, nil, 200), &j)
		return j
	}
	lease := func(j sdk.Job) map[string]string { return map[string]string{"X-Survey-Lease": j.Lease} }
	upload(casaID, "Hall", color.Black)
	first := claim()
	do("GET", jobs+"/photos/"+casaID, nil, worker, lease(first), 200)
	upload(villaID, "Outside", color.White)
	do("GET", jobs+"/photos/"+casaID, nil, worker, lease(first), 404)
	j := claim()
	if _, err := db.Exec(ctx, "UPDATE reconstruction_runs SET expires=now()-interval '1 minute' WHERE assignment=$1", s.ID); err != nil {
		t.Fatal(err)
	}
	recovered := claim()
	do("POST", jobs+"/report", sdk.Report{}, worker, lease(j), 404)
	j = recovered
	report := sdk.Report{ID: j.ID, Revision: j.Revision, Stage: 21, Run: "synthetic", State: "verified", Model: []byte(`{"asset":{"version":"2.0"},"buffers":[{"uri":"data:application/octet-stream;base64,AA=="}],"meshes":[{}]}`)}
	for _, p := range j.Photos {
		report.Sources = append(report.Sources, p.SHA)
	}
	draft := report
	draft.Stage, draft.State = 15, "processing"
	do("POST", jobs+"/report", draft, worker, lease(j), 200)
	read(do("GET", path, nil, specialist, nil, 200), &s)
	if s.Model == "" || s.Verified {
		t.Fatal("missing or verified draft")
	}
	do("GET", path+"/model", nil, specialist, nil, 200)
	act(specialist, "opened", "", 409)
	do("POST", jobs+"/report", report, worker, lease(j), 400)
	for i := range 21 {
		report.Checkpoints = append(report.Checkpoints, fmt.Sprintf("%064x", i+1))
	}
	do("POST", jobs+"/report", report, worker, lease(j), 200)
	read(do("GET", path, nil, specialist, nil, 200), &s)
	s.Profile = surveyProfile{"House", "Villa", "Main", "East", "1", "Hall", "0", "1", "Front", "None", "Yard", "", true}
	act(specialist, "save", "", 200)
	act(specialist, "opened", "", 409)
	do("GET", path+"/model", nil, specialist, nil, 200)
	act(specialist, "opened", "", 200)
	act(login("survey@example.test"), "submit", "", 409)
	// Changing evidence invalidates the previous model and its inspection.
	upload(casaJob, "Hall", color.RGBA{32, 90, 51, 255})
	act(specialist, "submit", "", 409)
	do("GET", path+"/model", nil, specialist, nil, 404)
	j = claim()
	do("POST", jobs+"/report", report, worker, lease(j), 400)
	report.Revision = j.Revision
	report.Sources = append(report.Sources, j.Photos[2].SHA)
	blocked := report
	blocked.Findings = []string{"unresolved door"}
	do("POST", jobs+"/report", blocked, worker, lease(j), 400)
	blocked.State = "correction_required"
	do("POST", jobs+"/report", blocked, worker, lease(j), 200)
	read(do("GET", path, nil, specialist, nil, 200), &s)
	act(specialist, "submit", "", 409)
	upload(villaJob, "Outside", color.RGBA{210, 10, 25, 255})
	j = claim()
	report.Revision = j.Revision
	report.Sources = append(report.Sources, j.Photos[3].SHA)
	do("POST", jobs+"/report", report, worker, lease(j), 200)
	read(do("GET", path, nil, specialist, nil, 200), &s)
	s.Profile.Confirmed = true
	act(specialist, "save", "", 200)
	do("GET", path+"/model", nil, specialist, nil, 200)
	act(specialist, "opened", "", 200)
	act(specialist, "submit", "", 200)
	act(admin, "return", "Clarify access", 200)
	act(specialist, "save", "", 200)
	act(specialist, "submit", "", 409)
	do("GET", path+"/model", nil, specialist, nil, 200)
	act(specialist, "opened", "", 200)
	act(specialist, "submit", "", 200)
	act(admin, "accept", "", 200)
	checkProperties(2)
	if len(s.Approvals) != 0 {
		t.Fatal("implicit release")
	}
	act(admin, "activate", "", 200)
	checkProperties(3)
	act(admin, "activate", "", 409)
	create.Property = s.Property
	create.Specialist = access.Profiles[0].ID
	read(do("POST", base, create, admin, nil, 200), &s)
	path = base + "/" + s.ID
	if s.Current == nil || s.Current.Name != "House" || s.Profile.Confirmed {
		t.Fatal(s)
	}
	s.Profile.Name = "Proposed change"
	act(specialist, "save", "", 200)
	var name string
	if err := db.QueryRow(ctx, "SELECT name FROM properties WHERE id=$1", s.Property).Scan(&name); err != nil || name != "House" {
		t.Fatal(name, err)
	}
	act(admin, "cancel", "", 200)
	do("GET", path, nil, specialist, nil, 404)
}
