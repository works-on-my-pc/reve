package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"image/jpeg"
	"io"
	"net/http"
	"slices"
	"strconv"

	"github.com/jackc/pgx/v5"
)

func surveyHash(data []byte) string { sum := sha256.Sum256(data); return hex.EncodeToString(sum[:]) }
func surveyDigest(s string) bool {
	b, err := hex.DecodeString(s)
	return err == nil && len(b) == sha256.Size && hex.EncodeToString(b) == s
}

func (a *app) uploadSurvey(w http.ResponseWriter, r *http.Request, u user) {
	id, key := r.PathValue("id"), r.PathValue("capture")
	if !validID(id) || !validID(key) {
		missing(w)
		return
	}
	ctx := r.Context()
	q := r.URL.Query()
	sha, mode, area := q.Get("sha256"), q.Get("mode"), q.Get("area")
	total, e := strconv.Atoi(q.Get("total"))
	offset, e2 := strconv.Atoi(q.Get("offset"))
	measurements := json.RawMessage(q.Get("measurements"))
	if len(measurements) == 0 {
		measurements = nil
	}
	chunk, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 2<<20))
	if err != nil || len(chunk) == 0 || !surveyDigest(sha) || e != nil || e2 != nil || offset < 0 || total < 1 || total > 32<<20 || offset > total-len(chunk) || !slices.Contains([]string{"depth", "sparse", "photo"}, mode) || len(measurements) > 4096 || measurements != nil && !json.Valid(measurements) {
		writeError(w, 400, "Send a valid capture, checksum and byte range.")
		return
	}
	if a.objects == nil {
		writeError(w, 503, "Private media storage is unavailable.")
		return
	}
	next := 0
	var rejected error
	err = pgx.BeginFunc(ctx, a.db, func(tx pgx.Tx) error {
		s, err := loadSurvey(ctx, tx, u, id, nil, true)
		if err != nil {
			return err
		}
		if !slices.Contains(s.Areas, area) {
			return surveyInvalid("Select an assigned survey area.")
		}
		_, err = tx.Exec(ctx, `INSERT INTO survey_captures(id,assignment,actor,area,mode,measurements,sha256,total,pending)
 VALUES($1,$2,$3,$4,$5,$6,$7,$8,''::bytea) ON CONFLICT DO NOTHING`, key, id, u.ID, area, mode, measurements, sha, total)
		if err != nil {
			return err
		}
		var data []byte
		var done bool
		err = tx.QueryRow(ctx, `SELECT pending,revision IS NOT NULL FROM survey_captures WHERE id=$1 AND assignment=$2 AND actor=$3 AND area=$4 AND mode=$5
 AND measurements IS NOT DISTINCT FROM $6::jsonb AND sha256=$7 AND total=$8`, key, id, u.ID, area, mode, measurements, sha, total).Scan(&data, &done)
		if errors.Is(err, pgx.ErrNoRows) {
			return workConflict("This capture or photograph already exists.")
		}
		if err != nil {
			return err
		}
		if done {
			next = total
			return nil
		}
		if !s.editable() {
			return workConflict("This visit is closed for capture.")
		}
		if offset > len(data) {
			return workConflict("Resume at the last synchronized byte.")
		}
		overlap := min(len(chunk), len(data)-offset)
		if !bytes.Equal(chunk[:overlap], data[offset:offset+overlap]) {
			return workConflict("Capture bytes changed during upload.")
		}
		data = append(data, chunk[overlap:]...)
		next = len(data)
		if next < total {
			_, err = tx.Exec(ctx, `UPDATE survey_captures SET pending=$2 WHERE id=$1`, key, data)
			return err
		}
		config, err := jpeg.DecodeConfig(bytes.NewReader(data))
		if err != nil || int64(config.Width)*int64(config.Height) > 64000000 || surveyHash(data) != sha {
			rejected = surveyInvalid("Check the original JPEG and its checksum.")
		}
		if rejected == nil {
			if _, err = jpeg.Decode(bytes.NewReader(data)); err != nil {
				rejected = surveyInvalid("Photograph is incomplete.")
			}
		}
		if rejected != nil {
			// A rejected partial upload must never leave the visit permanently pending.
			_, err = tx.Exec(ctx, `DELETE FROM survey_captures WHERE id=$1 AND revision IS NULL`, key)
			return err
		}
		object := "onboarding/" + id + "/photos/" + key + "/" + sha
		if err = a.objects.put(ctx, object, "image/jpeg", bytes.NewReader(data), int64(total)); err != nil {
			return err
		}
		if _, err = tx.Exec(ctx, `UPDATE survey_captures SET pending=NULL,object_key=$2,revision=$3 WHERE id=$1`, key, object, s.Revision+1); err != nil {
			return err
		}
		if _, err = tx.Exec(ctx, `UPDATE property_onboarding SET state='processing',revision=revision+1,version=version+1,profile=profile||'{"confirmed":false}'::jsonb WHERE id=$1`, id); err != nil {
			return err
		}
		_, err = tx.Exec(ctx, `INSERT INTO reconstruction_runs(assignment,revision) VALUES($1,$2)`, id, s.Revision+1)
		return err
	})
	if err == nil {
		err = rejected
	}
	writeRecord(w, map[string]any{"offset": next, "complete": next == total}, err)
}

func (a *app) privateSurveyBytes(ctx context.Context, key, sha string) ([]byte, error) {
	if a.objects == nil {
		return nil, &workFault{503, "Private media storage is unavailable."}
	}
	obj, err := a.objects.open(ctx, key, "", false)
	if err != nil {
		return nil, err
	}
	defer obj.body.Close()
	data, err := io.ReadAll(io.LimitReader(obj.body, (64<<20)+1))
	if err != nil {
		return nil, err
	}
	if len(data) > 64<<20 || surveyHash(data) != sha {
		return nil, errors.New("private survey object failed integrity check")
	}
	return data, nil
}
func (a *app) surveyFile(w http.ResponseWriter, r *http.Request, u user) {
	id, key := r.PathValue("id"), r.PathValue("capture")
	if !validID(id) || key != "" && !validID(key) {
		missing(w)
		return
	}
	ctx := r.Context()
	var data []byte
	session := tokenHash(requestToken(r))
	mime := "image/jpeg"
	err := pgx.BeginFunc(ctx, a.db, func(tx pgx.Tx) error {
		s, err := loadSurvey(ctx, tx, u, id, session, true)
		if err != nil {
			return err
		}
		var object, sha string
		if key == "" {
			mime = "model/gltf+json"
			err = tx.QueryRow(ctx, `SELECT model_key,model_sha FROM reconstruction_runs WHERE assignment=$1 AND revision=$2 AND model_key IS NOT NULL`, id, s.Revision).Scan(&object, &sha)
		} else {
			err = tx.QueryRow(ctx, `SELECT object_key,sha256 FROM survey_captures WHERE assignment=$1 AND id=$2 AND revision IS NOT NULL`, id, key).Scan(&object, &sha)
		}
		if err != nil {
			return err
		}
		data, err = a.privateSurveyBytes(ctx, object, sha)
		if err == nil && key == "" && r.Method == "GET" && r.Header.Get("Authorization") != "" && s.Verified && s.State == "verified" {
			_, err = tx.Exec(ctx, `INSERT INTO model_inspections(assignment,revision,actor,session_hash)
 VALUES($1,$2,$3,$4) ON CONFLICT DO NOTHING`, id, s.Revision, u.ID, session)
		}
		return err
	})
	if err != nil {
		writeRecord(w, nil, err)
		return
	}
	w.Header().Set("Content-Type", mime)
	w.Write(data)
}
