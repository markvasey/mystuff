package mounts

import (
	"bufio"
	"strings"
	"testing"
)

func TestParseMountsPrioritizesRootAndFiltersPseudoFS(t *testing.T) {
	sample := strings.Join([]string{
		"proc /proc proc rw,relatime 0 0",
		"tmpfs /run tmpfs rw,nosuid 0 0",
		"/dev/loop0 /snap/core20/100 squashfs ro 0 0",
		"/dev/nvme0n1p1 /boot/efi vfat rw 0 0",
		"/dev/mapper/data-root / ext4 rw,noatime 0 0",
		"/dev/mapper/data-root /home/user/bind ext4 rw,noatime 0 0",
		"/dev/sdb1 /media/markvasey/USB\\040Drive exfat rw 0 0",
	}, "\n")

	fakeStat := func(mp, dev, fstype string) (DriveInfo, error) {
		return DriveInfo{
			MountPoint: mp,
			Device:     dev,
			FSType:     fstype,
			IsPrimary:  mp == "/",
			TotalBytes: 1000,
			UsedBytes:  400,
			FreeBytes:  600,
		}, nil
	}

	got, err := parseMountsReader(bufio.NewScanner(strings.NewReader(sample)), fakeStat)
	if err != nil {
		t.Fatalf("parseMountsReader error: %v", err)
	}
	if len(got) != 3 {
		t.Fatalf("expected 3 real drives (/, /boot/efi, /media/markvasey/USB Drive), got %d: %+v", len(got), got)
	}
	if got[0].MountPoint != "/" || !got[0].IsPrimary {
		t.Fatalf("expected '/' first as primary, got %+v", got[0])
	}
	if got[1].MountPoint != "/boot/efi" {
		t.Fatalf("expected '/boot/efi' second, got %+v", got[1])
	}
	if got[2].MountPoint != "/media/markvasey/USB Drive" {
		t.Fatalf("expected unescaped '/media/markvasey/USB Drive', got %+v", got[2])
	}
}
