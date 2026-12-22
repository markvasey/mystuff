package mounts

import (
	"bufio"
	"os"
	"sort"
	"strings"
	"syscall"
)

// DriveInfo describes a mounted local filesystem and its block capacity.
type DriveInfo struct {
	MountPoint     string `json:"mountPoint"`
	Device         string `json:"device"`
	FSType         string `json:"fsType"`
	IsPrimary      bool   `json:"isPrimary"`
	TotalBytes     uint64 `json:"totalBytes"`
	UsedBytes      uint64 `json:"usedBytes"`
	FreeBytes      uint64 `json:"freeBytes"`      // unprivileged available bytes (Bavail)
	RawFreeBytes   uint64 `json:"rawFreeBytes"`   // raw free blocks including root-reserved (Bfree)
	TotalInodes    uint64 `json:"totalInodes"`
	UsedInodes     uint64 `json:"usedInodes"`
	FreeInodes     uint64 `json:"freeInodes"`
}

var ignoredFSTypes = map[string]bool{
	"autofs":          true,
	"binfmt_misc":     true,
	"bpf":             true,
	"cgroup":          true,
	"cgroup2":         true,
	"configfs":        true,
	"debugfs":         true,
	"devpts":          true,
	"devtmpfs":        true,
	"efivarfs":        true,
	"fuse.gvfsd-fuse": true,
	"fuse.portal":     true,
	"fusectl":         true,
	"hugetlbfs":       true,
	"mqueue":          true,
	"nsfs":            true,
	"overlay":         true,
	"proc":            true,
	"pstore":          true,
	"ramfs":           true,
	"rootfs":          true,
	"rpc_pipefs":      true,
	"securityfs":      true,
	" squashfs":       true,
	"squashfs":        true,
	"sysfs":           true,
	"tmpfs":           true,
	"tracefs":         true,
}

// StatMount queries live filesystem capacity and inode counts for mountPoint using statfs.
func StatMount(mountPoint, device, fsType string) (DriveInfo, error) {
	var st syscall.Statfs_t
	if err := syscall.Statfs(mountPoint, &st); err != nil {
		return DriveInfo{}, err
	}
	bsize := uint64(st.Bsize)
	if st.Frsize > 0 {
		bsize = uint64(st.Frsize)
	}
	total := st.Blocks * bsize
	rawFree := st.Bfree * bsize
	avail := st.Bavail * bsize
	var used uint64
	if total >= rawFree {
		used = total - rawFree
	}
	var usedInodes uint64
	if st.Files >= st.Ffree {
		usedInodes = st.Files - st.Ffree
	}
	return DriveInfo{
		MountPoint:   mountPoint,
		Device:       device,
		FSType:       fsType,
		IsPrimary:    mountPoint == "/",
		TotalBytes:   total,
		UsedBytes:    used,
		FreeBytes:    avail,
		RawFreeBytes: rawFree,
		TotalInodes:  st.Files,
		UsedInodes:   usedInodes,
		FreeInodes:   st.Ffree,
	}, nil
}

// Discover parses /proc/mounts and returns real mounted disk filesystems, with "/" first.
func Discover() ([]DriveInfo, error) {
	f, err := os.Open("/proc/mounts")
	if err != nil {
		// Fallback to "/" if /proc/mounts is unavailable
		info, serr := StatMount("/", "rootfs", "ext4")
		if serr != nil {
			return nil, err
		}
		return []DriveInfo{info}, nil
	}
	defer f.Close()

	return parseProcMounts(f, StatMount)
}

type statFunc func(mountPoint, device, fsType string) (DriveInfo, error)

func parseProcMounts(f *os.File, statFn statFunc) ([]DriveInfo, error) {
	return parseMountsReader(bufio.NewScanner(f), statFn)
}

func parseMountsReader(sc *bufio.Scanner, statFn statFunc) ([]DriveInfo, error) {
	var out []DriveInfo
	seenDevices := make(map[string]bool)
	seenMounts := make(map[string]bool)

	type rawMount struct {
		device string
		mount  string
		fstype string
	}
	var rawList []rawMount

	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		fields := strings.Fields(line)
		if len(fields) < 3 {
			continue
		}
		dev := unescapeOctal(fields[0])
		mp := unescapeOctal(fields[1])
		fstype := fields[2]

		if ignoredFSTypes[fstype] {
			continue
		}
		if strings.HasPrefix(mp, "/snap/") || strings.HasPrefix(mp, "/sys/") ||
			strings.HasPrefix(mp, "/proc/") || strings.HasPrefix(mp, "/run/") ||
			strings.HasPrefix(mp, "/dev/") {
			continue
		}
		// Only keep block devices (/dev/...), ZFS/Btrfs pools, or explicit /mnt /media mounts
		if !strings.HasPrefix(dev, "/dev/") && mp != "/" &&
			!strings.HasPrefix(mp, "/mnt/") && !strings.HasPrefix(mp, "/media/") {
			continue
		}
		rawList = append(rawList, rawMount{device: dev, mount: mp, fstype: fstype})
	}

	// Prioritize "/" first so bind-mounts of the root device (e.g. sandbox bind mounts) deduplicate cleanly to "/"
	sort.SliceStable(rawList, func(i, j int) bool {
		if rawList[i].mount == "/" {
			return true
		}
		if rawList[j].mount == "/" {
			return false
		}
		return len(rawList[i].mount) < len(rawList[j].mount)
	})

	for _, rm := range rawList {
		if seenMounts[rm.mount] {
			continue
		}
		if strings.HasPrefix(rm.device, "/dev/") && seenDevices[rm.device] {
			continue
		}
		info, err := statFn(rm.mount, rm.device, rm.fstype)
		if err != nil || info.TotalBytes == 0 {
			continue
		}
		seenMounts[rm.mount] = true
		if strings.HasPrefix(rm.device, "/dev/") {
			seenDevices[rm.device] = true
		}
		out = append(out, info)
	}

	// Ensure "/" is always present as primary fallback even inside restricted mount namespaces
	hasRoot := false
	for _, d := range out {
		if d.MountPoint == "/" {
			hasRoot = true
			break
		}
	}
	if !hasRoot {
		if rootInfo, err := statFn("/", "/dev/root", "ext4"); err == nil && rootInfo.TotalBytes > 0 {
			out = append([]DriveInfo{rootInfo}, out...)
		}
	}

	sort.SliceStable(out, func(i, j int) bool {
		if out[i].MountPoint == "/" {
			return true
		}
		if out[j].MountPoint == "/" {
			return false
		}
		return out[i].MountPoint < out[j].MountPoint
	})
	return out, nil
}

func unescapeOctal(s string) string {
	s = strings.ReplaceAll(s, `\040`, " ")
	s = strings.ReplaceAll(s, `\011`, "\t")
	s = strings.ReplaceAll(s, `\012`, "\n")
	s = strings.ReplaceAll(s, `\134`, `\`)
	return s
}
