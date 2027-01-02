package main

import (
	"encoding/json"
	"fmt"
	"strings"
	"testing"

	sdk "github.com/reve-llc/reve/server/reconstructv1"
)

func TestOnboardingReleaseAuthority(t *testing.T) {
	db := workspaceTestDatabase(t)
	ctx := t.Context()
	pass, worker := token(), token()
	t.Setenv("REVE_RECONSTRUCTION_TOKEN", worker)
	if err := migrate(ctx, db); err != nil {
		t.Fatal(err)
	}
	if err := seed(ctx, db, pass); err != nil {
		t.Fatal(err)
	}
	do := workspaceTestRequester(t, (&app{db: db}).handler())
	login := workspaceTestSignIn(t, do, pass)
	admin := login("manager@example.test")
	const base = "/api/v1/onboarding"
	const queue = base + "/worker/release"
	var id string
	if err := db.QueryRow(ctx, `INSERT INTO property_onboarding(manager_id,areas,instructions,state,version,revision,profile)
 SELECT id,ARRAY['test'],'','accepted',1,1,'{"name":"synthetic"}' FROM users WHERE role='manager' RETURNING id`).Scan(&id); err != nil {
		t.Fatal(err)
	}
	exec := func(q string, args ...any) {
		t.Helper()
		if _, err := db.Exec(ctx, q, args...); err != nil {
			t.Fatal(err)
		}
	}
	checks := []string{}
	for i := range 21 {
		checks = append(checks, fmt.Sprintf("%064x", i+1))
	}
	exec(`INSERT INTO reconstruction_runs(assignment,revision,stage,run_id,checkpoints,model_key,model_sha)
 VALUES($1,1,21,'test',$2,'key',$3)`, id, checks, sdk.Digest([]byte("test")))
	claim := func() *sdk.ReleaseJob {
		t.Helper()
		var j *sdk.ReleaseJob
		w := do("POST", queue+"/claim", []string{"test"}, worker, nil, 200)
		if e := json.Unmarshal(w.Body.Bytes(), &j); e != nil {
			t.Fatal(e)
		}
		return j
	}
	do("POST", queue+"/claim", []string{"test"}, admin, nil, 404)
	for i, target := range []string{"plan", "cutaway", "walkthrough"} {
		if claim() != nil {
			t.Fatal("claimed before all approvals")
		}
		do("POST", base+"/"+id, surveyCommand{Action: "approve", Version: i + 1, Note: target}, admin, nil, 200)
	}
	w := do("POST", queue+"/claim", []string{"unrelated"}, worker, nil, 200)
	if strings.TrimSpace(w.Body.String()) != "null" {
		t.Fatal("offered decision to worker without this candidate")
	}
	j := claim()
	if j == nil || j.Validate() != nil || claim() != nil {
		t.Fatal("expected exactly one lease", j)
	}
	post := func(j *sdk.ReleaseJob, v sdk.ReleaseReceipt, status int) {
		t.Helper()
		do("POST", queue+"/report", v, worker, map[string]string{"X-Survey-Lease": j.Lease}, status)
	}
	// Revocation blocks renewals under an otherwise valid lease.
	var property string
	if e := db.QueryRow(ctx, `SELECT property_id FROM property_members WHERE user_id=$1 LIMIT 1`, j.Approvals[0].Actor).Scan(&property); e != nil {
		t.Fatal(e)
	}
	exec(`DELETE FROM property_members WHERE user_id=$1`, j.Approvals[0].Actor)
	post(j, j.Receipt(), 404)
	exec(`INSERT INTO property_members(property_id,user_id) VALUES($1,$2)`, property, j.Approvals[0].Actor)
	post(j, j.Receipt(), 200)
	exec(`UPDATE reconstruction_runs SET release_expires=now()-interval '1 minute'`)
	recovered := claim()
	if recovered == nil || recovered.Lease == j.Lease {
		t.Fatal("failed to recover lease")
	}
	post(j, j.Receipt(), 404)
	v := recovered.Receipt()
	v.State = "verified"
	v.ReleaseRun = "stage-22"
	v.Checkpoint = strings.Repeat("f", 64)
	v.Parent = checks[10]
	post(recovered, v, 400)
	v.Parent = checks[20]
	post(recovered, v, 200)
	post(recovered, v, 404)
	if claim() != nil {
		t.Fatal("claimed already completed release")
	}
	var state, release string
	var stage int
	if err := db.QueryRow(ctx, `SELECT state,stage,release_status FROM property_onboarding o JOIN reconstruction_runs r ON o.id=r.assignment WHERE id=$1`, id).Scan(&state, &stage, &release); err != nil || state != "accepted" || stage != 21 || release != "verified" {
		t.Fatal(state, stage, release, err)
	}
}
