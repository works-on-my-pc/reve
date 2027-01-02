package main

import (
	"context"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

func onboardingRoute(pattern string) bool {
	switch pattern {
	case "GET /api/v1/notifications/{id}", "PUT /api/v1/push-device", "DELETE /api/v1/push-device":
		return true
	}
	return strings.Contains(pattern, " /api/v1/onboarding") || inspectionRoute(pattern) && !strings.HasSuffix(pattern, "/inspections")
}

func (a *app) onboardingRoutes(api *http.ServeMux) {
	for _, method := range []string{"GET ", "POST "} {
		api.HandleFunc(method+"/api/v1/onboarding", a.requireAccount(a.onboarding))
		api.HandleFunc(method+"/api/v1/onboarding/{id}", a.requireAccount(a.onboarding))
	}
	api.HandleFunc("PUT /api/v1/onboarding/{id}/captures/{capture}", a.requireAccount(a.uploadSurvey))
	api.HandleFunc("GET /api/v1/onboarding/{id}/captures/{capture}", a.requireAccount(a.surveyFile))
	api.HandleFunc("GET /api/v1/onboarding/{id}/model", a.requireAccount(a.surveyFile))
	a.workerRoutes(api)
}

type surveyProfile struct {
	Name        string `json:"name"`
	Type        string `json:"type"`
	Address     string `json:"address"`
	Location    string `json:"location"`
	Floors      string `json:"floors"`
	Rooms       string `json:"rooms"`
	Bedrooms    string `json:"bedrooms"`
	Bathrooms   string `json:"bathrooms"`
	Connections string `json:"connections"`
	Amenities   string `json:"amenities"`
	Exterior    string `json:"exterior"`
	Notes       string `json:"notes"`
	Confirmed   bool   `json:"confirmed"`
}

func (p surveyProfile) complete() bool {
	for _, v := range []string{p.Name, p.Type, p.Address, p.Location, p.Rooms, p.Connections, p.Amenities, p.Exterior} {
		if strings.TrimSpace(v) == "" {
			return false
		}
	}
	for i, v := range []string{p.Floors, p.Bedrooms, p.Bathrooms} {
		n, e := strconv.Atoi(v)
		if e != nil || n < 0 || i == 0 && n == 0 {
			return false
		}
	}
	return p.Confirmed
}

type surveyCapture struct {
	ID   string `json:"id"`
	Area string `json:"area"`
	SHA  string `json:"sha256"`
}
type onboardingAssignment struct {
	ID             string              `json:"id"`
	Manager        string              `json:"managerId"`
	Specialist     string              `json:"specialistId"`
	Property       string              `json:"propertyId"`
	Visit          *time.Time          `json:"visit,omitempty"`
	Instructions   string              `json:"instructions"`
	Areas          []string            `json:"areas"`
	State          string              `json:"state"`
	Version        int                 `json:"version"`
	Revision       int                 `json:"revision"`
	Profile        surveyProfile       `json:"profile"`
	Current        *surveyProfile      `json:"current,omitempty"`
	Stage          int                 `json:"stage"`
	Findings       []string            `json:"findings"`
	Suggestions    []string            `json:"suggestions"`
	Captures       []surveyCapture     `json:"captures"`
	Model          string              `json:"model"`
	Verified       bool                `json:"verified"`
	Opened         bool                `json:"opened"`
	History        []map[string]string `json:"history"`
	ReleaseStatus  string              `json:"releaseStatus"`
	ReleaseFinding string              `json:"releaseFinding"`
	Approvals      []string            `json:"approvals"`
	CanSubmit      bool                `json:"canSubmit"`
	Pending        bool                `json:"pending"`
}

const surveyAuthority = `(o.property_id IS NULL OR EXISTS(SELECT FROM property_members m WHERE m.user_id=o.manager_id AND m.property_id=o.property_id))
 AND EXISTS(SELECT FROM property_members m WHERE m.user_id=o.manager_id)`
const surveyScope = surveyAuthority + ` AND (($2='manager' AND o.manager_id=$1) OR
 ($2='onboarding' AND o.specialist_id=$1 AND o.state NOT IN ('draft','cancelled')))`

// Take the parent lock before reading dependent rows. Captures, worker reports
// and review commands all serialize here, including the final submit check.
func loadSurvey(ctx context.Context, tx pgx.Tx, u user, id string, session []byte, lock bool) (onboardingAssignment, error) {
	var s onboardingAssignment
	if lock {
		var key string
		if err := tx.QueryRow(ctx, `SELECT o.id FROM property_onboarding o WHERE `+surveyScope+` AND o.id=$3 FOR UPDATE`, u.ID, u.Role, id).Scan(&key); err != nil {
			return s, err
		}
	}
	return scanSurvey(tx.QueryRow(ctx, surveyProjection+" AND o.id=$4", u.ID, u.Role, session, id))
}

const surveyProjection = `SELECT o.id,o.manager_id,coalesce(o.specialist_id::text,''),coalesce(o.property_id::text,''),o.visit,o.instructions,o.areas,o.state,o.version,o.revision,o.profile,o.baseline,
 coalesce(r.stage,0),coalesce(r.findings,'{}'),coalesce(r.suggestions,'{}'),coalesce(r.model_sha,''),
 coalesce(o.state IN ('verified','submitted','returned','accepted') AND cardinality(r.findings)=0 AND
 cardinality(r.checkpoints)=21 AND r.stage=21 AND r.model_key IS NOT NULL AND
 (o.requested_at_revision IS NULL OR o.requested_at_revision<o.revision),false),
 EXISTS(SELECT FROM model_inspections i WHERE i.assignment=o.id AND i.revision=o.revision
 AND i.actor=$1 AND i.session_hash=$3 AND i.opened_at IS NOT NULL),
 coalesce((SELECT jsonb_agg(jsonb_build_object('id',id,'area',area,'sha256',sha256) ORDER BY revision)
 FROM survey_captures WHERE assignment=o.id AND revision IS NOT NULL),'[]'),
 EXISTS(SELECT FROM survey_captures WHERE assignment=o.id AND revision IS NULL),
 coalesce((SELECT jsonb_agg(jsonb_build_object('action',e.action,'actor',u.name,'note',e.note,'at',e.created_at)
 ORDER BY e.version) FROM onboarding_decisions e JOIN users u ON u.id=e.actor WHERE e.assignment=o.id),'[]'),
 coalesce(r.release_status,''),coalesce(r.release_finding,''),
 ARRAY(SELECT note FROM onboarding_decisions WHERE assignment=o.id AND action='approve' AND revision=o.revision)
 FROM property_onboarding o LEFT JOIN reconstruction_runs r ON r.assignment=o.id AND r.revision=o.revision
 WHERE ` + surveyScope

func scanSurvey(row pgx.Row) (onboardingAssignment, error) {
	var s onboardingAssignment
	err := row.Scan(&s.ID, &s.Manager, &s.Specialist, &s.Property, &s.Visit, &s.Instructions, &s.Areas,
		&s.State, &s.Version, &s.Revision, &s.Profile, &s.Current, &s.Stage, &s.Findings, &s.Suggestions,
		&s.Model, &s.Verified, &s.Opened, &s.Captures, &s.Pending, &s.History,
		&s.ReleaseStatus, &s.ReleaseFinding, &s.Approvals)
	s.CanSubmit = s.State == "verified" && s.Opened && s.ready()
	return s, err
}

func (s onboardingAssignment) ready() bool {
	if !s.Verified || s.Pending || !s.Profile.complete() || s.Stage != 21 || s.Model == "" || len(s.Findings) != 0 || len(s.Areas) == 0 {
		return false
	}
	for _, area := range s.Areas {
		if !slices.ContainsFunc(s.Captures, func(c surveyCapture) bool { return c.Area == area }) {
			return false
		}
	}
	return true
}
func (s onboardingAssignment) editable() bool {
	return !slices.Contains([]string{"draft", "cancelled", "accepted", "submitted"}, s.State)
}

type surveyCommand struct {
	Action       string        `json:"action"`
	Version      int           `json:"version"`
	Property     string        `json:"propertyId"`
	Specialist   string        `json:"specialistId"`
	Visit        string        `json:"visit"`
	Areas        []string      `json:"areas"`
	Instructions string        `json:"instructions"`
	Profile      surveyProfile `json:"profile"`
	Note         string        `json:"note"`
	Model        string        `json:"model"`
}

func surveyInvalid(message string) error { return &workFault{400, message} }

func (a *app) onboarding(w http.ResponseWriter, r *http.Request, u user) {
	id := r.PathValue("id")
	if id != "" && !validID(id) || u.Role != "manager" && u.Role != "onboarding" {
		missing(w)
		return
	}
	var input surveyCommand
	post := r.Method == "POST"
	if post && !readJSONLimit(w, r, &input, 64<<10) {
		return
	}
	ctx := r.Context()
	var result any
	session := tokenHash(requestToken(r))
	native := r.Header.Get("Authorization") != ""
	err := pgx.BeginFunc(ctx, a.db, func(tx pgx.Tx) error {
		if !post && id == "" {
			rows, err := tx.Query(ctx, surveyProjection+" ORDER BY o.visit NULLS LAST,o.created_at DESC", u.ID, u.Role, session)
			surveys, err := collect(rows, err, func(row pgx.CollectableRow) (onboardingAssignment, error) { return scanSurvey(row) })
			if err != nil {
				return err
			}
			people, properties := []map[string]string{}, []map[string]string{}
			if u.Role == "manager" {
				err = tx.QueryRow(ctx, `SELECT
 coalesce((SELECT jsonb_agg(jsonb_build_object('id',u.id,'name',u.name) ORDER BY u.name) FROM users u JOIN onboarding_specialists s ON s.specialist_id=u.id WHERE s.manager_id=$1 AND u.role='onboarding'),'[]'),
 coalesce((SELECT jsonb_agg(jsonb_build_object('id',p.id,'name',p.name) ORDER BY p.name) FROM properties p JOIN property_members m ON p.id=m.property_id WHERE m.user_id=$1),'[]')`, u.ID).Scan(&people, &properties)
				if err != nil {
					return err
				}
			}
			result = map[string]any{"assignments": surveys, "specialists": people, "properties": properties}
			return nil
		}
		if post {
			var err error
			if id == "" {
				id, err = createSurvey(ctx, tx, u, input)
			} else {
				var s onboardingAssignment
				s, err = loadSurvey(ctx, tx, u, id, session, true)
				if err == nil {
					err = s.change(ctx, tx, u, input, native, session)
				}
			}
			if err != nil {
				return err
			}
		}
		s, err := loadSurvey(ctx, tx, u, id, session, false)
		result = s
		return err
	})
	writeRecord(w, result, err)
}

func surveyAreas(areas []string) error {
	if len(areas) == 0 || len(areas) > 256 {
		return surveyInvalid("List each room and accessible exterior.")
	}
	for i, v := range areas {
		if v == "" || strings.TrimSpace(v) != v || len(v) > 200 || slices.Contains(areas[:i], v) {
			return surveyInvalid("Give each survey area a distinct name.")
		}
	}
	return nil
}
func (c surveyCommand) schedule(ctx context.Context, tx pgx.Tx, u user) (*time.Time, error) {
	if err := surveyAreas(c.Areas); err != nil {
		return nil, err
	}
	if c.Specialist != "" {
		if !validID(c.Specialist) {
			return nil, pgx.ErrNoRows
		}
		var ok bool
		if err := tx.QueryRow(ctx, `SELECT true FROM onboarding_specialists s JOIN users u ON u.id=s.specialist_id WHERE manager_id=$1 AND specialist_id=$2 AND u.role='onboarding'`, u.ID, c.Specialist).Scan(&ok); err != nil {
			return nil, err
		}
	}
	if c.Visit == "" {
		return nil, nil
	}
	date, err := time.Parse(time.RFC3339, c.Visit)
	if err != nil {
		return nil, surveyInvalid("Include a time zone for the visit.")
	}
	return &date, nil
}
func activeProfile(ctx context.Context, tx pgx.Tx, manager, property string) (*surveyProfile, error) {
	if property == "" {
		return nil, nil
	}
	if !validID(property) {
		return nil, pgx.ErrNoRows
	}
	var current surveyProfile
	err := tx.QueryRow(ctx, `SELECT coalesce(p.onboarding_profile,'{}') || jsonb_build_object('name',p.name)
 FROM properties p JOIN property_members m ON m.property_id=p.id WHERE p.id=$1 AND m.user_id=$2 FOR UPDATE OF p`, property, manager).Scan(&current)
	return &current, err
}

func createSurvey(ctx context.Context, tx pgx.Tx, u user, c surveyCommand) (string, error) {
	if u.Role != "manager" {
		return "", pgx.ErrNoRows
	}
	date, err := c.schedule(ctx, tx, u)
	if err != nil {
		return "", err
	}
	current, err := activeProfile(ctx, tx, u.ID, c.Property)
	if err != nil {
		return "", err
	}
	if current != nil {
		c.Profile = *current
	}
	c.Profile.Confirmed = false
	if strings.TrimSpace(c.Profile.Name) == "" {
		return "", surveyInvalid("Enter a property name.")
	}
	state := "draft"
	if c.Specialist != "" {
		state = "assigned"
	}
	var id string
	err = tx.QueryRow(ctx, `INSERT INTO property_onboarding(manager_id,property_id,specialist_id,visit,instructions,areas,state,profile,baseline)
 VALUES($1,nullif($2,'')::uuid,nullif($3,'')::uuid,$4,$5,$6,$7,$8,$9) RETURNING id`, u.ID, c.Property, c.Specialist, date, c.Instructions, c.Areas, state, c.Profile, current).Scan(&id)
	if err != nil {
		return "", err
	}
	return id, surveyEvent(ctx, tx, id, u.ID, state, "", true)
}

func surveyEvent(ctx context.Context, tx pgx.Tx, id, actor, action, note string, profile bool) error {
	if profile {
		if _, err := tx.Exec(ctx, `INSERT INTO property_profile_revisions SELECT id,version,profile,$2 FROM property_onboarding WHERE id=$1`, id, actor); err != nil {
			return err
		}
	}
	_, err := tx.Exec(ctx, `WITH event AS (
 INSERT INTO onboarding_decisions(assignment,actor,version,revision,action,note)
 SELECT id,$2,version,revision,$3,$4 FROM property_onboarding WHERE id=$1 RETURNING id
 ),added AS (
 INSERT INTO notifications(recipient_id,kind,record_id)
 SELECT CASE WHEN manager_id=$2 THEN specialist_id ELSE manager_id END,'onboarding',event.id
 FROM property_onboarding o,event WHERE o.id=$1 AND specialist_id IS NOT NULL AND $3 IN ('assigned','assign','return','request','message','submit','accept')
 RETURNING id,recipient_id) `+enqueueNotificationPush, id, actor, action, note)
	return err
}

func (s onboardingAssignment) change(ctx context.Context, tx pgx.Tx, u user, c surveyCommand, native bool, session []byte) error {
	admin := u.Role == "manager"
	if !admin && !slices.Contains([]string{"save", "opened", "message", "submit"}, c.Action) {
		return pgx.ErrNoRows
	}
	if s.Version != c.Version || s.State == "cancelled" {
		return workConflict("The assignment changed. Refresh before continuing.")
	}
	c.Note = strings.TrimSpace(c.Note)
	switch c.Action {
	case "assign":
		if s.State != "draft" && s.State != "assigned" || s.Pending || c.Specialist == "" {
			return workConflict("Choose a specialist before the survey begins.")
		}
		date, err := c.schedule(ctx, tx, u)
		if err != nil {
			return err
		}
		s.Visit, s.Areas, s.Specialist, s.Instructions, s.State = date, c.Areas, c.Specialist, c.Instructions, "assigned"
	case "save":
		if !s.editable() || strings.TrimSpace(c.Profile.Name) == "" {
			return workConflict("Save a named property during an open visit.")
		}
		for _, area := range s.Areas {
			if c.Areas != nil && !slices.Contains(c.Areas, area) {
				return surveyInvalid("Keep all required areas.")
			}
		}
		if c.Areas != nil {
			if err := surveyAreas(c.Areas); err != nil {
				return err
			}
			s.Areas = c.Areas
		}
		s.Profile = c.Profile
		if s.State == "returned" || s.State == "assigned" {
			s.State = "in_progress"
			if s.Verified && len(s.Findings) == 0 {
				s.State = "verified"
			}
		}
	case "request", "return":
		if c.Note == "" || c.Action == "return" && s.State != "submitted" || c.Action == "request" && !s.editable() {
			return workConflict("Specify the correction or the required photograph.")
		}
		s.State = "returned"
		if c.Action == "request" {
			s.State = "more_evidence_required"
			if _, err := tx.Exec(ctx, `UPDATE property_onboarding SET requested_at_revision=revision WHERE id=$1`, s.ID); err != nil {
				return err
			}
		}
		if _, err := tx.Exec(ctx, `DELETE FROM model_inspections WHERE assignment=$1 AND revision=$2`, s.ID, s.Revision); err != nil {
			return err
		}
	case "message":
		if c.Note == "" || s.Specialist == "" {
			return surveyInvalid("Enter a message for an assigned visit.")
		}
	case "opened":
		if !s.Verified || !native || s.State != "verified" || s.Model == "" || s.Model != c.Model || s.Pending {
			return workConflict("Download the current verified model on this phone.")
		}
		tag, err := tx.Exec(ctx, `UPDATE model_inspections SET opened_at=now()
 WHERE assignment=$1 AND revision=$2 AND session_hash=$3 AND actor=$4`, s.ID, s.Revision, session, u.ID)
		if err != nil {
			return err
		}
		if tag.RowsAffected() != 1 {
			return workConflict("Download this model before confirming inspection.")
		}
	case "submit":
		if !native || !s.CanSubmit {
			return workConflict("Confirm the profile, sync all areas and inspect the verified model on this phone.")
		}
		s.State = "submitted"
	case "accept":
		if s.State != "submitted" || !s.ready() {
			return workConflict("Review a complete submitted visit first.")
		}
		if s.Property != "" {
			current, err := activeProfile(ctx, tx, u.ID, s.Property)
			if err != nil {
				return err
			}
			if s.Current == nil || *current != *s.Current {
				return workConflict("The active property changed since assignment. Review a new proposal.")
			}
			if _, err = tx.Exec(ctx, `UPDATE properties SET name=$2,onboarding_profile=$3 WHERE id=$1`, s.Property, s.Profile.Name, s.Profile); err != nil {
				return err
			}
		}
		s.State = "accepted"
	case "activate":
		if s.State != "accepted" || s.Property != "" {
			return workConflict("Choose an accepted new property.")
		}
		if err := tx.QueryRow(ctx, `INSERT INTO properties(name,access_instructions,onboarding_profile) VALUES($1,'',$2) RETURNING id`, s.Profile.Name, s.Profile).Scan(&s.Property); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, `INSERT INTO property_members VALUES($1,$2)`, s.Property, u.ID); err != nil {
			return err
		}
	case "approve":
		if s.State != "accepted" || !slices.Contains([]string{"plan", "cutaway", "walkthrough"}, c.Note) || slices.Contains(s.Approvals, c.Note) {
			return workConflict("Select an outstanding model milestone.")
		}
	case "cancel":
		if s.State == "accepted" {
			return workConflict("Accepted visits cannot be cancelled.")
		}
		s.State = "cancelled"
	default:
		return surveyInvalid("Choose an onboarding action.")
	}
	_, err := tx.Exec(ctx, `UPDATE property_onboarding SET state=$2,profile=$3,version=version+1,visit=$4,
 instructions=$5,areas=$6,specialist_id=nullif($7,'')::uuid,property_id=nullif($8,'')::uuid WHERE id=$1`, s.ID, s.State, s.Profile, s.Visit, s.Instructions, s.Areas, s.Specialist, s.Property)
	if err != nil {
		return err
	}
	return surveyEvent(ctx, tx, s.ID, u.ID, c.Action, c.Note, c.Action == "save" || c.Action == "accept")
}
