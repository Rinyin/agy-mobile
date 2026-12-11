package server

import (
	"encoding/json"
	"log/slog"
	"net/http"
	"strings"

	"agy-bridge/internal/config"
)

// Unified API error codes (DESIGN_SPEC Section 4.2).
const (
	CodePathOutOfBounds = "PATH_OUT_OF_BOUNDS"
	CodeForbiddenPath   = "FORBIDDEN_PATH"
	CodeConflict        = "CONFLICT"
	CodeUnauthorized    = "UNAUTHORIZED"
	CodeAgyAuthRequired = "AGY_AUTH_REQUIRED"
	CodeAgyStarting     = "agy_starting"
	CodeSessionBusy     = "SESSION_BUSY"
	CodeNotFound        = "NOT_FOUND"
	CodeBadRequest      = "BAD_REQUEST"
	CodeBinaryFile      = "BINARY_FILE"
	CodeFileTooLarge    = "FILE_TOO_LARGE"
	CodeInternalError   = "INTERNAL_ERROR"
)

type apiErrorEnvelope struct {
	Error apiErrorBody `json:"error"`
}

type apiErrorBody struct {
	Code    string `json:"code"`
	Message string `json:"message"`
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func writeError(w http.ResponseWriter, status int, code, message string) {
	writeJSON(w, status, apiErrorEnvelope{
		Error: apiErrorBody{
			Code:    code,
			Message: message,
		},
	})
}

func writeAgyStartingError(w http.ResponseWriter) {
	w.Header().Set("Retry-After", "1")
	writeJSON(w, http.StatusServiceUnavailable, map[string]any{
		"error":     "agy runtime is still starting; please retry shortly",
		"code":      CodeAgyStarting,
		"retryable": true,
	})
}

// BearerAuthMiddleware validates `Authorization: Bearer <token>` in constant time.
func BearerAuthMiddleware(tokenSHA256 string, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		auth := r.Header.Get("Authorization")
		const prefix = "Bearer "
		if !strings.HasPrefix(auth, prefix) {
			writeError(w, http.StatusUnauthorized, CodeUnauthorized, "missing or invalid Authorization Bearer header")
			return
		}
		rawToken := strings.TrimSpace(strings.TrimPrefix(auth, prefix))
		if !config.VerifyToken(rawToken, tokenSHA256) {
			writeError(w, http.StatusUnauthorized, CodeUnauthorized, "invalid bearer token")
			return
		}
		next.ServeHTTP(w, r)
	})
}

// RecoverMiddleware catches unexpected handler panics and returns a structured 500 JSON error.
func RecoverMiddleware(logger *slog.Logger, next http.Handler) http.Handler {
	if logger == nil {
		logger = slog.Default()
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer func() {
			if rec := recover(); rec != nil {
				logger.Error("http handler panic recovered", "path", r.URL.Path, "panic", rec)
				writeError(w, http.StatusInternalServerError, CodeInternalError, "internal server error")
			}
		}()
		next.ServeHTTP(w, r)
	})
}
