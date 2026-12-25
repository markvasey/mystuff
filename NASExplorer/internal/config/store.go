package config

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

const encPrefix = "enc:v1:"

// Protocol constants for NAS drives.
const (
	ProtocolSMB  = "smb"
	ProtocolSMB1 = "smb1"
	ProtocolSFTP = "sftp"
	ProtocolFTP  = "ftp"
)

// Backup job mode constants.
const (
	JobModeAdditive = "additive"
	JobModeMirror   = "mirror"
)

// DriveConfig holds connection settings for a single NAS drive.
type DriveConfig struct {
	ID           string `json:"id"`
	Name         string `json:"name"`
	Host         string `json:"host"`
	Port         int    `json:"port"`
	Protocol     string `json:"protocol"` // "smb", "sftp", "ftp"
	Username     string `json:"username"`
	Domain       string `json:"domain,omitempty"`
	Password     string `json:"-"`                     // decrypted in memory only
	EncryptedPwd string `json:"encryptedPwd,omitempty"` // stored on disk
	HasPassword  bool   `json:"hasPassword"`
	DefaultShare string `json:"defaultShare"`
	Notes        string `json:"notes,omitempty"`
}

// DriveUpdateInput is the payload accepted when creating or updating a drive.
type DriveUpdateInput struct {
	ID            string `json:"id"`
	Name          string `json:"name"`
	Host          string `json:"host"`
	Port          int    `json:"port"`
	Protocol      string `json:"protocol"`
	Username      string `json:"username"`
	Domain        string `json:"domain"`
	Password      string `json:"password"`
	ClearPassword bool   `json:"clearPassword"`
	DefaultShare  string `json:"defaultShare"`
	Notes         string `json:"notes"`
}

// BackupJob defines a repeatable one-way backup (additive or mirror) from a local read-only directory to one or more NAS drives.
type BackupJob struct {
	ID          string     `json:"id"`
	Name        string     `json:"name"`
	Mode        string     `json:"mode"` // "additive" (default) or "mirror"
	SourceDir   string     `json:"sourceDir"`
	DriveIDs    []string   `json:"driveIds"`
	DriveID     string     `json:"driveId,omitempty"` // legacy single-drive field migrated into DriveIDs
	Share       string     `json:"share"`             // empty = use each target drive's DefaultShare
	DestDir     string     `json:"destDir"`
	Excludes    []string   `json:"excludes"`
	LastRunAt   *time.Time `json:"lastRunAt,omitempty"`
	LastStatus  string     `json:"lastStatus,omitempty"`
	LastSummary string     `json:"lastSummary,omitempty"`
}

// EffectiveMode returns "mirror" or "additive" (defaulting empty/unknown values to "additive").
func (j BackupJob) EffectiveMode() string {
	if strings.EqualFold(strings.TrimSpace(j.Mode), JobModeMirror) {
		return JobModeMirror
	}
	return JobModeAdditive
}

// TargetDriveIDs returns the deduplicated list of target drive IDs for this job.
func (j BackupJob) TargetDriveIDs() []string {
	out := make([]string, 0, len(j.DriveIDs))
	seen := make(map[string]bool)
	for _, id := range j.DriveIDs {
		id = strings.TrimSpace(id)
		key := strings.ToLower(id)
		if id != "" && !seen[key] {
			seen[key] = true
			out = append(out, id)
		}
	}
	if len(out) == 0 {
		id := strings.TrimSpace(j.DriveID)
		if id != "" {
			out = append(out, id)
		}
	}
	return out
}

// BackupRunRecord stores an audit entry of a completed or failed backup run.
type BackupRunRecord struct {
	ID           string    `json:"id"`
	JobID        string    `json:"jobId"`
	JobName      string    `json:"jobName"`
	Mode         string    `json:"mode,omitempty"` // "additive" or "mirror"
	DriveID      string    `json:"driveId"`
	DriveName    string    `json:"driveName"`
	StartedAt    time.Time `json:"startedAt"`
	FinishedAt   time.Time `json:"finishedAt"`
	Status       string    `json:"status"` // "success", "cancelled", "error"
	FilesCopied  int       `json:"filesCopied"`
	FilesDeleted int       `json:"filesDeleted,omitempty"`
	FilesSkipped int       `json:"filesSkipped"`
	BytesCopied  int64     `json:"bytesCopied"`
	ErrorCount   int       `json:"errorCount"`
	Message      string    `json:"message,omitempty"`
}

// AppConfig represents the persisted JSON configuration.
type AppConfig struct {
	Drives       []DriveConfig     `json:"drives"`
	Jobs         []BackupJob       `json:"jobs"`
	History      []BackupRunRecord `json:"history"`
	MirrorSeeded bool              `json:"mirrorSeeded,omitempty"`
}

// Store manages loading, saving, and encrypting credentials in AppConfig.
type Store struct {
	mu         sync.RWMutex
	configPath string
	key        []byte
	cfg        AppConfig
}

// DefaultDir returns ~/.config/nasexplorer.
func DefaultDir() (string, error) {
	cfgRoot, err := os.UserConfigDir()
	if err != nil || cfgRoot == "" {
		home, herr := os.UserHomeDir()
		if herr != nil {
			return "", fmt.Errorf("resolving home dir: %w", herr)
		}
		cfgRoot = filepath.Join(home, ".config")
	}
	return filepath.Join(cfgRoot, "nasexplorer"), nil
}

// NewStore initializes or loads the encrypted store from dir.
func NewStore(dir string) (*Store, error) {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, fmt.Errorf("creating config dir: %w", err)
	}
	keyPath := filepath.Join(dir, "master.key")
	key, err := loadOrCreateKey(keyPath)
	if err != nil {
		return nil, err
	}

	s := &Store{
		configPath: filepath.Join(dir, "config.json"),
		key:        key,
	}

	if _, err := os.Stat(s.configPath); errors.Is(err, os.ErrNotExist) {
		s.cfg = defaultSeedConfig()
		if err := s.saveLocked(); err != nil {
			return nil, err
		}
		return s, nil
	}

	if err := s.loadLocked(); err != nil {
		return nil, err
	}
	return s, nil
}

func loadOrCreateKey(path string) ([]byte, error) {
	data, err := os.ReadFile(path)
	if err == nil {
		decoded, derr := base64.StdEncoding.DecodeString(strings.TrimSpace(string(data)))
		if derr == nil && len(decoded) == 32 {
			return decoded, nil
		}
	}
	key := make([]byte, 32)
	if _, err := io.ReadFull(rand.Reader, key); err != nil {
		return nil, fmt.Errorf("generating master key: %w", err)
	}
	encoded := base64.StdEncoding.EncodeToString(key)
	if err := os.WriteFile(path, []byte(encoded+"\n"), 0o600); err != nil {
		return nil, fmt.Errorf("writing master key: %w", err)
	}
	return key, nil
}

func defaultMirrorJob(home string) BackupJob {
	if home == "" {
		home, _ = os.UserHomeDir()
		if home == "" {
			home = "/home/markvasey"
		}
	}
	return BackupJob{
		ID:        "dropbox-mirror",
		Name:      "Dropbox — Full Copy (Mirror)",
		Mode:      JobModeMirror,
		SourceDir: filepath.Join(home, "Dropbox"),
		DriveIDs:  []string{}, // starts unchecked when no mirror exists yet
		Share:     "",
		DestDir:   "MyBook/Data/DropboxMirror",
		Excludes:  []string{".dropbox", ".dropbox.cache", "*.tmp", ".DS_Store"},
	}
}

func defaultSeedConfig() AppConfig {
	home, _ := os.UserHomeDir()
	if home == "" {
		home = "/home/markvasey"
	}
	return AppConfig{
		Drives: []DriveConfig{
			{
				ID:           "mycloud",
				Name:         "MyCloud",
				Host:         "MyCloud-YEHN6T.local",
				Port:         445,
				Protocol:     ProtocolSMB,
				DefaultShare: "Public",
				Notes:        "SMB 3.0.2 via mDNS (.local survives router DHCP changes)",
			},
			{
				ID:           "wdmycloud",
				Name:         "WD My Cloud",
				Host:         "WDMyCloud.local",
				Port:         445,
				Protocol:     ProtocolSMB,
				DefaultShare: "Public",
				Notes:        "SMB 3.0.2 via mDNS (.local survives router DHCP changes)",
			},
			{
				ID:           "seagate",
				Name:         "Seagate Central",
				Host:         "Seagate-415D93.local",
				Port:         22,
				Protocol:     ProtocolSFTP,
				Username:     "admin",
				DefaultShare: "Data/Public",
				Notes:        "SFTP port 22 via mDNS (.local survives router DHCP changes)",
			},
		},
		Jobs: []BackupJob{
			{
				ID:        "dropbox-backups",
				Name:      "Dropbox — Backups Folder (Additive)",
				Mode:      JobModeAdditive,
				SourceDir: filepath.Join(home, "Dropbox", "Backups"),
				DriveIDs:  []string{"mycloud", "wdmycloud", "seagate"},
				Share:     "",
				DestDir:   "MyBook/Data/Dropbox/Backups",
				Excludes:  []string{".dropbox", ".dropbox.cache", "*.tmp", ".DS_Store"},
			},
			{
				ID:        "dropbox-full",
				Name:      "Dropbox — Full Copy (Additive)",
				Mode:      JobModeAdditive,
				SourceDir: filepath.Join(home, "Dropbox"),
				DriveIDs:  []string{"mycloud", "wdmycloud", "seagate"},
				Share:     "",
				DestDir:   "MyBook/Data/Dropbox",
				Excludes:  []string{".dropbox", ".dropbox.cache", "*.tmp", ".DS_Store"},
			},
			defaultMirrorJob(home),
		},
		History:      []BackupRunRecord{},
		MirrorSeeded: true,
	}
}

func (s *Store) encrypt(plain string) (string, error) {
	if plain == "" {
		return "", nil
	}
	block, err := aes.NewCipher(s.key)
	if err != nil {
		return "", err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return "", err
	}
	nonce := make([]byte, gcm.NonceSize())
	if _, err := io.ReadFull(rand.Reader, nonce); err != nil {
		return "", err
	}
	ct := gcm.Seal(nonce, nonce, []byte(plain), nil)
	return encPrefix + base64.StdEncoding.EncodeToString(ct), nil
}

func (s *Store) decrypt(token string) (string, error) {
	if token == "" {
		return "", nil
	}
	if !strings.HasPrefix(token, encPrefix) {
		return "", errors.New("unrecognized encrypted secret format")
	}
	raw, err := base64.StdEncoding.DecodeString(strings.TrimPrefix(token, encPrefix))
	if err != nil {
		return "", err
	}
	block, err := aes.NewCipher(s.key)
	if err != nil {
		return "", err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return "", err
	}
	if len(raw) < gcm.NonceSize() {
		return "", errors.New("ciphertext too short")
	}
	nonce, ct := raw[:gcm.NonceSize()], raw[gcm.NonceSize():]
	pt, err := gcm.Open(nil, nonce, ct, nil)
	if err != nil {
		return "", err
	}
	return string(pt), nil
}

func (s *Store) loadLocked() error {
	raw, err := os.ReadFile(s.configPath)
	if err != nil {
		return fmt.Errorf("reading config: %w", err)
	}
	var cfg AppConfig
	if err := json.Unmarshal(raw, &cfg); err != nil {
		return fmt.Errorf("parsing config: %w", err)
	}
	for i := range cfg.Drives {
		if cfg.Drives[i].EncryptedPwd != "" {
			pwd, derr := s.decrypt(cfg.Drives[i].EncryptedPwd)
			if derr != nil {
				return fmt.Errorf("decrypting password for drive %s: %w", cfg.Drives[i].ID, derr)
			}
			cfg.Drives[i].Password = pwd
			cfg.Drives[i].HasPassword = pwd != ""
		}
	}
	if cfg.Jobs == nil {
		cfg.Jobs = []BackupJob{}
	}
	hasMirror := false
	for i := range cfg.Jobs {
		cfg.Jobs[i].Mode = cfg.Jobs[i].EffectiveMode()
		cfg.Jobs[i].DriveIDs = cfg.Jobs[i].TargetDriveIDs()
		cfg.Jobs[i].DriveID = ""
		if cfg.Jobs[i].Mode == JobModeMirror || strings.EqualFold(cfg.Jobs[i].ID, "dropbox-mirror") {
			hasMirror = true
		}
	}
	needsSave := false
	if !cfg.MirrorSeeded {
		if !hasMirror {
			cfg.Jobs = append(cfg.Jobs, defaultMirrorJob(""))
		}
		cfg.MirrorSeeded = true
		needsSave = true
	}
	if cfg.History == nil {
		cfg.History = []BackupRunRecord{}
	}
	for i := range cfg.History {
		if cfg.History[i].Mode == "" {
			cfg.History[i].Mode = JobModeAdditive
		}
	}
	s.cfg = cfg
	if needsSave {
		return s.saveLocked()
	}
	return nil
}

func (s *Store) saveLocked() error {
	for i := range s.cfg.Drives {
		if s.cfg.Drives[i].Password != "" {
			enc, err := s.encrypt(s.cfg.Drives[i].Password)
			if err != nil {
				return err
			}
			s.cfg.Drives[i].EncryptedPwd = enc
			s.cfg.Drives[i].HasPassword = true
		} else {
			s.cfg.Drives[i].EncryptedPwd = ""
			s.cfg.Drives[i].HasPassword = false
		}
	}
	out, err := json.MarshalIndent(s.cfg, "", "  ")
	if err != nil {
		return err
	}
	tmp := s.configPath + ".tmp"
	if err := os.WriteFile(tmp, out, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, s.configPath)
}

// ListDrivesPublic returns drive configs with secrets redacted.
func (s *Store) ListDrivesPublic() []DriveConfig {
	s.mu.RLock()
	defer s.mu.RUnlock()
	res := make([]DriveConfig, len(s.cfg.Drives))
	for i, d := range s.cfg.Drives {
		d.Password = ""
		d.EncryptedPwd = ""
		d.HasPassword = s.cfg.Drives[i].Password != ""
		res[i] = d
	}
	return res
}

// GetDriveFull returns a drive config including its decrypted in-memory password.
func (s *Store) GetDriveFull(id string) (DriveConfig, bool) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	for _, d := range s.cfg.Drives {
		if strings.EqualFold(d.ID, id) {
			return d, true
		}
	}
	return DriveConfig{}, false
}

// UpsertDrive creates or updates a drive configuration.
func (s *Store) UpsertDrive(in DriveUpdateInput) (DriveConfig, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	in.Name = strings.TrimSpace(in.Name)
	in.Host = strings.TrimSpace(in.Host)
	in.Protocol = strings.ToLower(strings.TrimSpace(in.Protocol))
	if in.Name == "" || in.Host == "" {
		return DriveConfig{}, errors.New("drive name and host are required")
	}
	if in.Protocol == "" {
		in.Protocol = ProtocolSMB
	}
	if in.Protocol != ProtocolSMB && in.Protocol != ProtocolSMB1 && in.Protocol != ProtocolSFTP && in.Protocol != ProtocolFTP {
		return DriveConfig{}, fmt.Errorf("unsupported protocol %q", in.Protocol)
	}
	if in.Port <= 0 {
		switch in.Protocol {
		case ProtocolSMB, ProtocolSMB1:
			in.Port = 445
		case ProtocolSFTP:
			in.Port = 22
		case ProtocolFTP:
			in.Port = 21
		}
	}
	if in.ID == "" {
		in.ID = slugify(in.Name)
	}

	idx := -1
	for i, d := range s.cfg.Drives {
		if strings.EqualFold(d.ID, in.ID) {
			idx = i
			break
		}
	}

	var pwd string
	if idx >= 0 {
		pwd = s.cfg.Drives[idx].Password
	}
	if in.ClearPassword {
		pwd = ""
	} else if in.Password != "" {
		pwd = in.Password
	}

	d := DriveConfig{
		ID:           in.ID,
		Name:         in.Name,
		Host:         in.Host,
		Port:         in.Port,
		Protocol:     in.Protocol,
		Username:     strings.TrimSpace(in.Username),
		Domain:       strings.TrimSpace(in.Domain),
		Password:     pwd,
		HasPassword:  pwd != "",
		DefaultShare: strings.Trim(strings.TrimSpace(in.DefaultShare), "/\\"),
		Notes:        strings.TrimSpace(in.Notes),
	}

	if idx >= 0 {
		s.cfg.Drives[idx] = d
	} else {
		s.cfg.Drives = append(s.cfg.Drives, d)
	}

	if err := s.saveLocked(); err != nil {
		return DriveConfig{}, err
	}
	pub := d
	pub.Password = ""
	pub.EncryptedPwd = ""
	return pub, nil
}

// DeleteDrive removes a drive by ID.
func (s *Store) DeleteDrive(id string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	next := make([]DriveConfig, 0, len(s.cfg.Drives))
	found := false
	for _, d := range s.cfg.Drives {
		if strings.EqualFold(d.ID, id) {
			found = true
			continue
		}
		next = append(next, d)
	}
	if !found {
		return fmt.Errorf("drive %q not found", id)
	}
	s.cfg.Drives = next
	return s.saveLocked()
}

// ListJobs returns all configured backup jobs.
func (s *Store) ListJobs() []BackupJob {
	s.mu.RLock()
	defer s.mu.RUnlock()
	res := make([]BackupJob, len(s.cfg.Jobs))
	copy(res, s.cfg.Jobs)
	return res
}

// GetJob finds a job by ID.
func (s *Store) GetJob(id string) (BackupJob, bool) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	for _, j := range s.cfg.Jobs {
		if strings.EqualFold(j.ID, id) {
			return j, true
		}
	}
	return BackupJob{}, false
}

// UpsertJob adds or updates a backup job.
func (s *Store) UpsertJob(job BackupJob) (BackupJob, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	job.Name = strings.TrimSpace(job.Name)
	job.Mode = job.EffectiveMode()
	job.SourceDir = strings.TrimSpace(job.SourceDir)
	job.DriveIDs = job.TargetDriveIDs()
	job.DriveID = ""
	job.Share = strings.Trim(strings.TrimSpace(job.Share), "/\\")
	job.DestDir = strings.Trim(strings.TrimSpace(job.DestDir), "/\\")

	if job.Name == "" || job.SourceDir == "" {
		return BackupJob{}, errors.New("job name and source directory are required")
	}
	if job.Mode == JobModeAdditive && len(job.DriveIDs) == 0 {
		return BackupJob{}, errors.New("at least one target drive is required")
	}
	if job.Mode == JobModeMirror && (job.DestDir == "" || job.DestDir == ".") {
		return BackupJob{}, errors.New("mirror destination path inside share cannot be empty (refusing to mirror onto share root)")
	}
	if job.ID == "" {
		job.ID = slugify(job.Name) + "-" + fmt.Sprintf("%d", time.Now().Unix()%10000)
	}
	cleanedExcludes := make([]string, 0, len(job.Excludes))
	for _, ex := range job.Excludes {
		ex = strings.TrimSpace(ex)
		if ex != "" {
			cleanedExcludes = append(cleanedExcludes, ex)
		}
	}
	job.Excludes = cleanedExcludes

	idx := -1
	for i, existing := range s.cfg.Jobs {
		if strings.EqualFold(existing.ID, job.ID) {
			idx = i
			// Preserve last run status fields when editing job settings
			job.LastRunAt = existing.LastRunAt
			job.LastStatus = existing.LastStatus
			job.LastSummary = existing.LastSummary
			break
		}
	}
	if idx >= 0 {
		s.cfg.Jobs[idx] = job
	} else {
		s.cfg.Jobs = append(s.cfg.Jobs, job)
	}
	if err := s.saveLocked(); err != nil {
		return BackupJob{}, err
	}
	return job, nil
}

// DeleteJob removes a backup job.
func (s *Store) DeleteJob(id string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	next := make([]BackupJob, 0, len(s.cfg.Jobs))
	found := false
	for _, j := range s.cfg.Jobs {
		if strings.EqualFold(j.ID, id) {
			found = true
			continue
		}
		next = append(next, j)
	}
	if !found {
		return fmt.Errorf("job %q not found", id)
	}
	s.cfg.Jobs = next
	return s.saveLocked()
}

// RecordBackupRun updates the job's last-run metadata and appends to run history (capped at 30).
func (s *Store) RecordBackupRun(rec BackupRunRecord) error {
	s.mu.Lock()
	defer s.mu.Unlock()

	for i := range s.cfg.Jobs {
		if strings.EqualFold(s.cfg.Jobs[i].ID, rec.JobID) {
			t := rec.FinishedAt
			s.cfg.Jobs[i].LastRunAt = &t
			s.cfg.Jobs[i].LastStatus = rec.Status
			s.cfg.Jobs[i].LastSummary = rec.Message
			if rec.Mode == "" {
				rec.Mode = s.cfg.Jobs[i].EffectiveMode()
			}
			break
		}
	}
	if rec.Mode == "" {
		rec.Mode = JobModeAdditive
	}
	s.cfg.History = append([]BackupRunRecord{rec}, s.cfg.History...)
	if len(s.cfg.History) > 30 {
		s.cfg.History = s.cfg.History[:30]
	}
	return s.saveLocked()
}

// ListHistory returns recent backup run records.
func (s *Store) ListHistory() []BackupRunRecord {
	s.mu.RLock()
	defer s.mu.RUnlock()
	res := make([]BackupRunRecord, len(s.cfg.History))
	copy(res, s.cfg.History)
	return res
}

func slugify(s string) string {
	var b strings.Builder
	for _, r := range strings.ToLower(s) {
		if (r >= 'a' && r <= 'z') || (r >= '0' && r <= '9') {
			b.WriteRune(r)
		} else if b.Len() > 0 && !strings.HasSuffix(b.String(), "-") {
			b.WriteRune('-')
		}
	}
	out := strings.Trim(b.String(), "-")
	if out == "" {
		return "item"
	}
	return out
}
