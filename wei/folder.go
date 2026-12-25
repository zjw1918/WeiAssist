package main

import (
	"errors"
	"io/fs"
	"log"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"time"
)

// Why a workspace's folder can't be deleted with it (Workspace.Keeps).
const (
	keepsPlace  = "place"  // not a project folder in the home folder
	keepsShared = "shared" // another workspace uses files in it, or it is in another one's folder
	keepsGone   = "gone"   // there is none
)

var errHome = errors.New("the home folder can't be a workspace: choose a folder in it, such as ~/my-app")

// resolved is dir with every link followed; dir itself when it isn't there.
func resolved(dir string) string {
	if r, err := filepath.EvalSymlinks(dir); err == nil {
		return r
	}
	return filepath.Clean(dir)
}

func within(dir, parent string) bool {
	return dir == parent || strings.HasPrefix(dir, strings.TrimSuffix(parent, "/")+"/")
}

// holdsHome: dir is the home folder, or that is in it. Everything of the user is there, so it is no project.
func holdsHome(dir string) bool { return within(resolved(os.Getenv("HOME")), resolved(dir)) }

// keeps says why the folder of w can't be deleted with it; empty: it can.
func (s *server) keeps(w *Workspace) string { // locked
	h := os.Getenv("HOME")
	if !within(w.Dir, h) {
		h = resolved(h) // the same place by its other name
	}
	rel, err := filepath.Rel(h, w.Dir)
	// Hidden folders are programs' own, ~/sessions has the files of every conversation, ~/storage is the phone's.
	if err != nil || strings.HasPrefix(rel, ".") || rel == "sessions" || rel == "storage" {
		return keepsPlace
	}
	dir, err := filepath.EvalSymlinks(w.Dir)
	if errors.Is(err, fs.ErrNotExist) {
		return keepsGone
	}
	if err != nil || dir != filepath.Join(resolved(h), rel) { // a link on the way: it is really somewhere else
		return keepsPlace
	}
	for _, o := range s.workspaces {
		if o == w {
			continue
		}
		// A workspace of the home folder, from before there could be none, holds every other.
		if other := resolved(o.Dir); within(other, dir) || within(dir, other) && !holdsHome(other) {
			return keepsShared
		}
	}
	for _, p := range s.panes {
		if p.Workspace != w.ID && within(resolved(p.Dir), dir) {
			return keepsShared
		}
	}
	return ""
}

func keepsError(why string) error {
	switch why {
	case "", keepsGone:
		return nil
	case keepsShared:
		return errors.New("another workspace uses files in this folder, so it was not deleted")
	}
	return errors.New("only a project folder in the home folder can be deleted")
}

// closeWorkspace ends its panes and forgets it. Its folder stays, unless the user wants the files deleted too.
func (s *server) closeWorkspace(q Request) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	w := s.workspace(q.Workspace)
	if w == nil {
		return errors.New("there is no such workspace")
	}
	if q.Files {
		if q.From != "" {
			return errors.New("only the user can delete a workspace's files")
		}
		if err := keepsError(s.keeps(w)); err != nil { // before anything ends
			return err
		}
	}
	var ended []string
	for _, p := range slices.Clone(s.panes) {
		if p.Workspace == w.ID {
			ended = append(ended, p.ID)
			s.drop(p)
		}
	}
	s.workspaces = slices.DeleteFunc(s.workspaces, func(o *Workspace) bool { return o == w })
	s.changed()
	s.lockIfIdle()
	if !q.Files {
		return nil
	}
	// What ran there may still be writing; `wei run` makes it end after a while.
	running := func(id string) bool { return s.runs[id] > 0 }
	for end := time.Now().Add(grace + 3*time.Second); slices.ContainsFunc(ended, running) && time.Now().Before(end); {
		s.mu.Unlock()
		time.Sleep(50 * time.Millisecond)
		s.mu.Lock()
	}
	if why := s.keeps(w); why != "" { // asked again: a new workspace may have come meanwhile
		return keepsError(why)
	}
	return discard(w.Dir)
}

func trash() string { return filepath.Join(home(), "trash") }

// discard deletes a folder. It is gone at once, however much is in it; its files go after that.
func discard(dir string) error {
	if err := os.MkdirAll(trash(), 0o700); err != nil {
		return err
	}
	_ = os.Chmod(dir, 0o700) // a folder that can't be written to can't be moved
	if err := os.Rename(dir, filepath.Join(trash(), randomHex(8))); err != nil {
		return err
	}
	go emptyTrash()
	return nil
}

// emptyTrash also finishes, when wei starts, what it could not before it ended. Links are deleted, never followed. The
// trash itself stays: something else may be on its way there.
func emptyTrash() {
	found, _ := os.ReadDir(trash())
	for _, e := range found {
		dir := filepath.Join(trash(), e.Name())
		if os.RemoveAll(dir) == nil {
			continue
		}
		// Some tools (Go's module cache) make folders that can't be written to.
		_ = filepath.WalkDir(dir, func(p string, d fs.DirEntry, err error) error {
			if d != nil && d.IsDir() {
				_ = os.Chmod(p, 0o700)
			}
			return nil
		})
		if err := os.RemoveAll(dir); err != nil {
			log.Printf("deleted files are still in %s: %v", dir, err)
		}
	}
}
