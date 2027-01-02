package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"image/color"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	sdk "github.com/reve-llc/reve/server/reconstructv1"
)

const surveyAPI = "/api/v1/onboarding"

type surveyTestHost struct {
	db                      *pgxpool.Pool
	handler                 http.Handler
	do                      workspaceTestRequest
	admin, worker, password string
}

func newSurveyTestHost(t *testing.T) surveyTestHost {
	t.Helper()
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
	handler := (&app{db: db, objects: &testStore{}}).handler()
	do := workspaceTestRequester(t, handler)
	admin := workspaceTestSignIn(t, do, password)("manager@example.test")
	return surveyTestHost{db, handler, do, admin, worker, password}
}

func surveyResponse[T any](t *testing.T, w *httptest.ResponseRecorder) T {
	t.Helper()
	var result T
	if err := json.NewDecoder(w.Body).Decode(&result); err != nil {
		t.Fatal(err)
	}
	return result
}

func (h surveyTestHost) device(t *testing.T, manager, name string) sessionResult {
	t.Helper()
	invite := surveyResponse[deviceInvitation](t, h.do("POST", "/api/v1/device-accounts", map[string]string{"name": name, "role": "onboarding"}, manager, nil, 201))
	return surveyResponse[sessionResult](t, h.do("POST", "/api/v1/native/session/invitation", map[string]string{"token": invite.Token}, "", nil, 201))
}

func surveyUpload(path, id string, data []byte) string {
	return fmt.Sprintf("%s/captures/%s?area=Hall&mode=photo&sha256=%s&total=%d&offset=", path, id, surveyHash(data), len(data))
}

func TestOnboardingAssignmentScope(t *testing.T) {
	h := newSurveyTestHost(t)
	ctx := t.Context()
	// Two managers share an operational property, but have separate survey rosters.
	invite, err := issueInvitation(ctx, h.db, "other-admin@example.test", "manager", casaID, nil)
	if err != nil {
		t.Fatal(err)
	}
	h.do("POST", "/api/v1/invitations/accept", map[string]string{"name": "Other", "password": h.password, "token": invite.Token}, "", nil, 204)
	manager := workspaceTestSignIn(t, h.do, h.password)("other-admin@example.test")
	first := h.device(t, manager, "First")
	next := h.device(t, manager, "Second")
	cmd := surveyCommand{Specialist: first.User.ID, Profile: surveyProfile{Name: "Private draft"}, Areas: []string{"Hall"}}
	h.do("POST", surveyAPI, cmd, h.admin, nil, 404)
	cmd.Property = villaID
	h.do("POST", surveyAPI, cmd, manager, nil, 404)
	cmd.Property = ""
	s := surveyResponse[onboardingAssignment](t, h.do("POST", surveyAPI, cmd, manager, nil, 200))
	path := surveyAPI + "/" + s.ID
	h.do("GET", path, nil, h.admin, nil, 404)
	h.do("GET", path, nil, next.Token, nil, 404)
	for _, action := range []string{"assign", "return", "cancel", "activate", "request", "approve"} {
		h.do("POST", path, surveyCommand{Action: action, Version: s.Version, Note: "plan"}, first.Token, nil, 404)
	}
	const inbox = "/api/v1/schedule-notifications"
	notices := surveyResponse[[]notification](t, h.do("GET", inbox, nil, first.Token, nil, 200))
	if len(notices) != 1 {
		t.Fatal(notices)
	}

	// Reassignment invalidates previously delivered links and queued changes.
	cmd.Action, cmd.Version, cmd.Specialist = "assign", s.Version, next.User.ID
	s = surveyResponse[onboardingAssignment](t, h.do("POST", path, cmd, manager, nil, 200))
	h.do("GET", path, nil, first.Token, nil, 404)
	h.do("POST", path, surveyCommand{Action: "message", Version: s.Version, Note: "Old phone"}, first.Token, nil, 404)
	h.do("GET", "/api/v1/notifications/"+notices[0].ID, nil, first.Token, nil, 404)
	if got := surveyResponse[[]notification](t, h.do("GET", inbox, nil, first.Token, nil, 200)); len(got) != 0 {
		t.Fatal(got)
	}
	photo := evidenceJPEG(t, color.Black)
	endpoint := surveyUpload(path, casaJob, photo)
	h.do("PUT", endpoint+"0", photo, first.Token, nil, 404)
	h.do("PUT", endpoint+"0", photo, next.Token, nil, 200)
	h.do("GET", path+"/captures/"+casaJob, nil, first.Token, nil, 404)
	h.do("GET", path+"/captures/"+casaJob, nil, h.admin, nil, 404)
	if got := h.do("GET", path+"/captures/"+casaJob, nil, next.Token, nil, 200); !bytes.Equal(got.Body.Bytes(), photo) {
		t.Fatal("original not preserved")
	}
	job := surveyResponse[sdk.Job](t, h.do("POST", surveyAPI+"/worker/claim", nil, h.worker, nil, 200))
	lease := map[string]string{"X-Survey-Lease": job.Lease}
	h.do("GET", surveyAPI+"/worker/photos/"+casaJob, nil, h.worker, lease, 200)

	// A sweep must leave the draft outside the operational membership trigger.
	if err := runSchedules(ctx, h.db, time.Now().UTC().Add(time.Hour)); err != nil {
		t.Fatal(err)
	}
	var isolated bool
	err = h.db.QueryRow(ctx, `SELECT NOT EXISTS(SELECT FROM properties WHERE name='Private draft')
 AND NOT EXISTS(SELECT FROM property_members WHERE user_id IN ($1,$2))
 AND NOT EXISTS(SELECT FROM property_automation WHERE property_id=$3)
 AND NOT EXISTS(SELECT FROM jobs WHERE property_id=$3)`, first.User.ID, next.User.ID, s.ID).Scan(&isolated)
	if err != nil || !isolated {
		t.Fatal("draft escaped into operational data", err)
	}

	// A manager losing their last membership must also cut off existing leases.
	if _, err = h.db.Exec(ctx, "DELETE FROM property_members WHERE user_id=$1", s.Manager); err != nil {
		t.Fatal(err)
	}
	h.do("GET", path, nil, next.Token, nil, 404)
	h.do("GET", path+"/captures/"+casaJob, nil, next.Token, nil, 404)
	h.do("GET", surveyAPI+"/worker/photos/"+casaJob, nil, h.worker, lease, 404)
	if got := surveyResponse[[]notification](t, h.do("GET", inbox, nil, next.Token, nil, 200)); len(got) != 0 {
		t.Fatal("inactive assignment notice", got)
	}
}

// A synthetic transport stands in for an independently tested worker. Exercise
// the public lease/report boundary without mutating any run, verdict or scene.
func (h surveyTestHost) report(t *testing.T, assignment string, blocked bool) {
	t.Helper()
	const path = surveyAPI + "/worker"
	job := surveyResponse[sdk.Job](t, h.do("POST", path+"/claim", nil, h.worker, nil, 200))
	if job.ID != assignment {
		t.Fatal("unexpected lease", job.ID)
	}
	r := sdk.Report{
		ID: assignment, Revision: job.Revision, State: "verified", Stage: 21, Run: "fixture-" + assignment,
		Model: []byte(`{"asset":{"version":"2.0"},"buffers":[{"uri":"data:application/octet-stream;base64,AA=="}],"meshes":[{}]}`),
	}
	for i := range 21 {
		r.Checkpoints = append(r.Checkpoints, fmt.Sprintf("%064x", i+1))
	}
	for _, photo := range job.Photos {
		r.Sources = append(r.Sources, photo.SHA)
	}
	if blocked {
		r.State = "more_evidence_required"
		r.Findings = []string{"Missing the opposite side of the door"}
	}
	h.do("POST", path+"/report", r, h.worker, map[string]string{"X-Survey-Lease": job.Lease}, 200)
}

func TestOnboardingConcurrentProposals(t *testing.T) {
	h := newSurveyTestHost(t)
	phone := h.device(t, h.admin, "Surveyor")
	var submitted []onboardingAssignment
	for i, captureID := range []string{casaJob, villaJob} {
		cmd := surveyCommand{Specialist: phone.User.ID, Property: casaID, Areas: []string{"Hall"}}
		s := surveyResponse[onboardingAssignment](t, h.do("POST", surveyAPI, cmd, h.admin, nil, 200))
		path := surveyAPI + "/" + s.ID
		read := func() onboardingAssignment {
			return surveyResponse[onboardingAssignment](t, h.do("GET", path, nil, phone.Token, nil, 200))
		}
		if i == 0 {
			photo := evidenceJPEG(t, color.Black)
			h.do("PUT", surveyUpload(path, casaID, photo)+"0", photo, phone.Token, nil, 200)
			h.report(t, s.ID, true)
			blocked := read()
			if blocked.Verified || blocked.CanSubmit || blocked.Model == "" || len(blocked.Findings) == 0 {
				t.Fatal("stage 21 with a finding must still be a draft", blocked)
			}
			h.do("GET", path+"/model", nil, phone.Token, nil, 200)
			h.do("POST", path, surveyCommand{Action: "opened", Version: blocked.Version, Model: blocked.Model}, phone.Token, nil, 409)
		}
		photo := evidenceJPEG(t, color.White)
		url := surveyUpload(path, captureID, photo)
		h.do("PUT", url+"0", photo, phone.Token, nil, 200)
		h.report(t, s.ID, false)
		s = read()
		proposed := surveyProfile{Name: fmt.Sprintf("Proposal %d", i), Type: "House", Address: "Example", Location: "West", Floors: "1", Rooms: "Hall 2x3", Bedrooms: "0", Bathrooms: "1", Connections: "Entry", Amenities: "None", Exterior: "Yard", Confirmed: true}
		save := surveyCommand{Action: "save", Version: s.Version, Profile: proposed}
		s = surveyResponse[onboardingAssignment](t, h.do("POST", path, save, phone.Token, nil, 200))
		h.do("POST", path, save, phone.Token, nil, 409)
		open := surveyCommand{Action: "opened", Version: s.Version, Model: s.Model}
		h.do("HEAD", path+"/model", nil, phone.Token, nil, 200)
		h.do("POST", path, open, phone.Token, nil, 409)
		h.do("GET", path+"/model", nil, phone.Token, nil, 200)
		s = surveyResponse[onboardingAssignment](t, h.do("POST", path, open, phone.Token, nil, 200))
		if !s.CanSubmit {
			t.Fatal("ready visit should be submittable")
		}
		submit := surveyCommand{Action: "submit", Version: s.Version}
		if i == 0 {
			// A partial upload must block submission. A rejected upload must not
			// contaminate the current revision or leave an unrecoverable pending row.
			// Use an unseen checksum and then change the last part.
			data := evidenceJPEG(t, color.RGBA{R: 100, G: 42, B: 8, A: 255})
			partial := surveyUpload(path, villaID, data)
			h.do("PUT", partial+"0", data[:10], phone.Token, nil, 200)
			if pending := read(); !pending.Pending || pending.CanSubmit {
				t.Fatal(pending)
			}
			h.do("POST", path, submit, phone.Token, nil, 409)
			data[11] ^= 1
			h.do("PUT", partial+"10", data[10:], phone.Token, nil, 400)
			if clean := read(); clean.Pending || clean.Revision != s.Revision || !clean.CanSubmit {
				t.Fatal(clean)
			}
		}
		// A web cookie alone cannot attest to native inspection.
		h.do("POST", path, submit, "", map[string]string{"Cookie": sessionCookie + "=" + phone.Token}, 409)
		s = surveyResponse[onboardingAssignment](t, h.do("POST", path, submit, phone.Token, nil, 200))
		submitted = append(submitted, s)
	}

	// These are different assignments with different locks, but the same
	// operational baseline. Only one acceptance may write that property.
	results := make(chan *httptest.ResponseRecorder, 2)
	start := make(chan struct{})
	for _, s := range submitted {
		body, err := json.Marshal(surveyCommand{Action: "accept", Version: s.Version})
		if err != nil {
			t.Fatal(err)
		}
		req := httptest.NewRequest("POST", surveyAPI+"/"+s.ID, bytes.NewReader(body))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Authorization", "Bearer "+h.admin)
		go func() {
			<-start
			w := httptest.NewRecorder()
			h.handler.ServeHTTP(w, req)
			results <- w
		}()
	}
	close(start)
	first, second := <-results, <-results
	if second.Code == 200 {
		first, second = second, first
	}
	if first.Code != 200 || second.Code != 409 {
		t.Fatalf("conflicting proposals got %d and %d", first.Code, second.Code)
	}
	winner := surveyResponse[onboardingAssignment](t, first)
	var consistent bool
	err := h.db.QueryRow(t.Context(), `SELECT
 p.name=$2 AND p.onboarding_profile=$3::jsonb
 AND (SELECT count(*) FROM property_onboarding WHERE property_id=p.id AND state='submitted')=1
 AND (SELECT count(*) FROM onboarding_decisions WHERE action='accept')=1
 AND EXISTS(SELECT FROM property_profile_revisions WHERE assignment=$4 AND version=$5 AND profile=p.onboarding_profile)
 FROM properties p WHERE id=$1`, casaID, winner.Profile.Name, winner.Profile, winner.ID, winner.Version).Scan(&consistent)
	if err != nil || !consistent {
		t.Fatal("acceptance was not atomic", err)
	}
}

// One login has two authorized profiles on the same visit, and two phones.
// Inspection must belong to the precise profile, phone and evidence revision.
func TestOnboardingInspectionIdentity(t *testing.T) {
	h := newSurveyTestHost(t)
	const email = "manager@example.test"
	invite := surveyResponse[invitation](t, h.do("POST", "/api/v1/invitations", map[string]string{"role": "onboarding", "email": email}, h.admin, nil, 201))
	h.do("POST", "/api/v1/invitations/accept", map[string]string{"name": "Other role", "password": h.password, "token": invite.Token}, "", nil, 204)
	access := surveyResponse[workspaceAccess](t, h.do("GET", "/api/v1/workspace", nil, h.admin, nil, 200))
	var specialist string
	for _, profile := range access.Profiles {
		if profile.Role == "onboarding" {
			if len(profile.Properties) != 0 {
				t.Fatal("linked profile inherited operational membership")
			}
			specialist = profile.ID
		}
	}
	if specialist == "" {
		t.Fatal("missing specialist profile")
	}
	headers := map[string]string{"X-Reve-Context": specialist, "X-Reve-Profile": specialist}
	otherPhone := workspaceTestSignIn(t, h.do, h.password)(email)
	cmd := surveyCommand{Profile: surveyProfile{Name: "Visit"}, Specialist: specialist, Areas: []string{"Hall"}}
	h.do("POST", surveyAPI, cmd, h.admin, headers, 404)
	s := surveyResponse[onboardingAssignment](t, h.do("POST", surveyAPI, cmd, h.admin, nil, 200))
	path := surveyAPI + "/" + s.ID
	photo := evidenceJPEG(t, color.White)
	h.do("PUT", surveyUpload(path, casaJob, photo)+"0", photo, h.admin, headers, 200)
	h.report(t, s.ID, false)
	s = surveyResponse[onboardingAssignment](t, h.do("GET", path, nil, h.admin, headers, 200))
	inspect := func(session string, profile map[string]string, status int) {
		t.Helper()
		open := surveyCommand{Action: "opened", Version: s.Version, Model: s.Model}
		response := h.do("POST", path, open, session, profile, status)
		if status == 200 {
			s = surveyResponse[onboardingAssignment](t, response)
			if !s.Opened {
				t.Fatal("inspection not recorded")
			}
		}
	}
	// Manager download in a shared session cannot authorize the specialist.
	h.do("GET", path+"/model", nil, h.admin, nil, 200)
	inspect(h.admin, headers, 409)
	h.do("GET", path+"/model", nil, h.admin, headers, 200)
	inspect(otherPhone, headers, 409)
	// Interleaved downloads and inspection confirmations must not overwrite each other.
	h.do("GET", path+"/model", nil, otherPhone, headers, 200)
	inspect(h.admin, nil, 200)
	inspect(h.admin, headers, 200)
	if surveyResponse[onboardingAssignment](t, h.do("GET", path, nil, otherPhone, headers, 200)).Opened {
		t.Fatal("other phone inherited inspection")
	}
	inspect(otherPhone, headers, 200)
	for _, profile := range []map[string]string{nil, headers} {
		if !surveyResponse[onboardingAssignment](t, h.do("GET", path, nil, h.admin, profile, 200)).Opened {
			t.Fatal("prior inspection lost")
		}
	}
	request := surveyCommand{Action: "request", Version: s.Version, Note: "Show the doorway"}
	h.do("POST", path, request, h.admin, headers, 404)
	h.do("POST", path, request, h.admin, nil, 200)
	for _, session := range []string{h.admin, otherPhone} {
		current := surveyResponse[onboardingAssignment](t, h.do("GET", path, nil, session, headers, 200))
		if current.Verified || current.Opened || current.CanSubmit {
			t.Fatal("photo request must reopen the visit on every phone")
		}
	}
}
