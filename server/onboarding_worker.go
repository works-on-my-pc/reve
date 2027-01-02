package main

import (
	"bytes"
	"context"
	"crypto/subtle"
	"errors"
	"net/http"
	"os"

	"github.com/jackc/pgx/v5"
	sdk "github.com/reve-llc/reve/server/reconstructv1"
)

func (a *app) workerRoutes(api *http.ServeMux) {
	for _, path := range []string{
		"POST /api/v1/onboarding/worker/claim",
		"GET /api/v1/onboarding/worker/photos/{capture}",
		"POST /api/v1/onboarding/worker/report",
		"POST /api/v1/onboarding/worker/release/claim",
		"POST /api/v1/onboarding/worker/release/report",
	} {
		api.HandleFunc(path, a.surveyWorker)
	}
}

func surveySources(ctx context.Context, tx pgx.Tx, id string) ([]sdk.Photo, error) {
	rows, err := tx.Query(ctx, `SELECT id,sha256 FROM survey_captures WHERE assignment=$1 AND revision IS NOT NULL ORDER BY revision`, id)
	return collect(rows, err, pgx.RowToStructByPos[sdk.Photo])
}

const surveyQueue = ` FROM property_onboarding o JOIN reconstruction_runs r ON r.assignment=o.id AND r.revision=o.revision
 WHERE o.state='processing' AND ` + surveyAuthority

func (a *app) surveyWorker(w http.ResponseWriter, r *http.Request) {
	credential := os.Getenv("REVE_RECONSTRUCTION_TOKEN")
	if len(credential) < 32 || subtle.ConstantTimeCompare([]byte(r.Header.Get("Authorization")), []byte("Bearer "+credential)) != 1 {
		missing(w)
		return
	}
	switch r.URL.Path {
	case "/api/v1/onboarding/worker/release/claim":
		a.claimRelease(w, r)
		return
	case "/api/v1/onboarding/worker/release/report":
		a.reportRelease(w, r)
		return
	}
	ctx := r.Context()
	var report sdk.Report
	claim := r.URL.Path == "/api/v1/onboarding/worker/claim"
	if !claim && r.Method == "POST" && !readJSONLimit(w, r, &report, 90<<20) {
		return
	}
	var job sdk.Job
	var photo []byte
	err := pgx.BeginFunc(ctx, a.db, func(tx pgx.Tx) error {
		if claim {
			err := tx.QueryRow(ctx, `SELECT o.id,o.revision`+surveyQueue+` AND (r.expires IS NULL OR r.expires<now())
 ORDER BY r.created_at FOR UPDATE OF o,r SKIP LOCKED LIMIT 1`).Scan(&job.ID, &job.Revision)
			if err != nil {
				return err
			}
			job.Lease = token()
			if _, err = tx.Exec(ctx, `UPDATE reconstruction_runs SET lease=$3,expires=now()+interval '5 minutes' WHERE assignment=$1 AND revision=$2`, job.ID, job.Revision, tokenHash(job.Lease)); err != nil {
				return err
			}
			job.Photos, err = surveySources(ctx, tx, job.ID)
			return err
		}
		lease := r.Header.Get("X-Survey-Lease")
		if !validToken(lease) {
			return pgx.ErrNoRows
		}
		err := tx.QueryRow(ctx, `SELECT o.id,o.revision`+surveyQueue+` AND r.lease=$1 AND r.expires>now() FOR UPDATE OF o,r`, tokenHash(lease)).Scan(&job.ID, &job.Revision)
		if err != nil {
			return err
		}
		if key := r.PathValue("capture"); key != "" {
			if !validID(key) {
				return pgx.ErrNoRows
			}
			var object, sha string
			if err = tx.QueryRow(ctx, `SELECT object_key,sha256 FROM survey_captures WHERE assignment=$1 AND id=$2 AND revision IS NOT NULL`, job.ID, key).Scan(&object, &sha); err != nil {
				return err
			}
			photo, err = a.privateSurveyBytes(ctx, object, sha)
			return err
		}
		job.Photos, err = surveySources(ctx, tx, job.ID)
		if err != nil {
			return err
		}
		if err = report.Validate(job); err != nil {
			return surveyInvalid(err.Error())
		}
		var key, sha string
		if len(report.Model) > 0 {
			if a.objects == nil || len(report.Model) > 64<<20 {
				return workConflict("Private model storage unavailable.")
			}
			sha = sdk.Digest(report.Model)
			key = "onboarding/" + job.ID + "/models/" + token()
			if err = a.objects.put(ctx, key, "model/gltf+json", bytes.NewReader(report.Model), int64(len(report.Model))); err != nil {
				return err
			}
		}
		_, err = tx.Exec(ctx, `UPDATE reconstruction_runs SET stage=$3,run_id=coalesce(nullif($4,''),run_id),
 findings=CASE WHEN $10 AND $8='' AND $3>=15 THEN findings ELSE coalesce($5::text[],'{}') END,
 suggestions=coalesce($6::text[],'{}'), checkpoints=$7,
 model_key=CASE WHEN $3>=15 THEN coalesce(nullif($8,''),model_key) END,
 model_sha=CASE WHEN $3>=15 THEN coalesce(nullif($9,''),model_sha) END,
 expires=now()+interval '5 minutes' WHERE assignment=$1 AND revision=$2`,
			job.ID, job.Revision, report.Stage, report.Run, report.Findings, report.Suggestions, report.Checkpoints, key, sha, report.State == "processing")
		if err != nil {
			return err
		}
		_, err = tx.Exec(ctx, `UPDATE property_onboarding SET state=$2 WHERE id=$1`, job.ID, report.State)
		return err
	})
	if claim && errors.Is(err, pgx.ErrNoRows) {
		w.WriteHeader(204)
		return
	}
	if err == nil && photo != nil {
		w.Header().Set("Content-Type", "image/jpeg")
		w.Write(photo)
		return
	}
	writeRecord(w, job, err)
}
