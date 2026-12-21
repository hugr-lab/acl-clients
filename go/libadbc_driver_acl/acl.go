package main

import (
	"github.com/apache/arrow-go/v18/arrow/memory"

	"github.com/hugr-lab/acl-clients/go/acladbc"
	"github.com/hugr-lab/acl-clients/go/aclaws"
)

func newDriver(alloc memory.Allocator) *acladbc.Driver {
	return acladbc.NewDriver(alloc).WithWorkloadSource("aws", aclaws.WebIdentity)
}
