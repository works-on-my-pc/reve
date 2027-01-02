package main

import (
	"errors"
	"net/http"

	"github.com/jackc/pgx/v5"
	sdk "github.com/reve-llc/reve/server/reconstructv1"
)

// Recheck the operator, profile, evidence, immutable source chain and all
// three independent human decisions on every claim, renewal and receipt.
const releaseCandidate = `SELECT o.id,o.revision,r.run_id,r.model_sha,r.checkpoints,decisions.approvals
 FROM property_onboarding o
 JOIN reconstruction_runs r ON r.assignment=o.id AND r.revision=o.revision
 JOIN users admin ON admin.id=o.manager_id AND admin.role='manager'
 CROSS JOIN LATERAL (
    SELECT jsonb_agg(jsonb_build_object('Target',d.note,'DecisionID',d.id,'Actor',d.actor) ORDER BY d.version) approvals
    FROM onboarding_decisions d
    WHERE d.assignment=o.id AND d.revision=o.revision AND d.actor=o.manager_id AND d.action='approve'
    AND d.note IN ('plan','cutaway','walkthrough')
 ) decisions
 WHERE o.state='accepted' AND r.stage=21 AND r.run_id IS NOT NULL AND cardinality(r.checkpoints)=21
 AND r.model_sha IS NOT NULL AND r.model_key IS NOT NULL AND cardinality(r.findings)=0
 AND jsonb_array_length(decisions.approvals)=3 AND ` + surveyAuthority

func (a *app) claimRelease(w http.ResponseWriter, r *http.Request) {
	var runs []string
	if !readJSONLimit(w, r, &runs, 64<<10) {
		return
	}
	if len(runs) < 1 || len(runs) > 100 {
		writeRecord(w, nil, surveyInvalid("Request up to 100 release candidates."))
		return
	}
	ctx := r.Context()
	var job sdk.ReleaseJob
	err := pgx.BeginFunc(ctx, a.db, func(tx pgx.Tx) error {
		err := tx.QueryRow(ctx, releaseCandidate+` AND r.run_id=ANY($1::text[])
 AND (r.release_status='' OR r.release_status='processing' AND r.release_expires<now())
 ORDER BY r.created_at FOR UPDATE OF o,r SKIP LOCKED LIMIT 1`, runs).
			Scan(&job.ID, &job.Revision, &job.Run, &job.ModelSHA, &job.Checkpoints, &job.Approvals)
		if err != nil {
			return err
		}
		if err = job.Validate(); err != nil {
			return err
		}
		job.Lease = token()
		_, err = tx.Exec(ctx, `UPDATE reconstruction_runs SET release_status='processing',
 release_lease=$3,release_expires=now()+interval '5 minutes' WHERE assignment=$1 AND revision=$2`,
			job.ID, job.Revision, tokenHash(job.Lease))
		return err
	})
	if errors.Is(err, pgx.ErrNoRows) {
		writeJSON(w, 200, nil)
		return
	}
	writeRecord(w, job, err)
}

func (a *app) reportRelease(w http.ResponseWriter, r *http.Request) {
	lease := r.Header.Get("X-Survey-Lease")
	if !validToken(lease) {
		missing(w)
		return
	}
	var receipt sdk.ReleaseReceipt
	if !readJSON(w, r, &receipt) {
		return
	}
	ctx := r.Context()
	err := pgx.BeginFunc(ctx, a.db, func(tx pgx.Tx) error {
		var job sdk.ReleaseJob
		err := tx.QueryRow(ctx, releaseCandidate+` AND r.release_status='processing' AND r.release_lease=$1
 AND r.release_expires>now() FOR UPDATE OF o,r`, tokenHash(lease)).
			Scan(&job.ID, &job.Revision, &job.Run, &job.ModelSHA, &job.Checkpoints, &job.Approvals)
		if err != nil {
			return err
		}
		if err = receipt.Validate(job); err != nil {
			return surveyInvalid(err.Error())
		}
		_, err = tx.Exec(ctx, `UPDATE reconstruction_runs SET release_status=$3,release_finding=$4,
 release_run=nullif($5,''),release_checkpoint=nullif($6,''),
 release_lease=CASE WHEN $3='processing' THEN release_lease END,
 release_expires=CASE WHEN $3='processing' THEN now()+interval '5 minutes' END
 WHERE assignment=$1 AND revision=$2`, job.ID, job.Revision, receipt.State, receipt.Finding, receipt.ReleaseRun, receipt.Checkpoint)
		return err
	})
	writeRecord(w, struct{}{}, err)
}
