package protocol

import (
	"testing"

	"google.golang.org/protobuf/proto"
)

func TestDecodeRegisterAckDeployment(t *testing.T) {
	const deployment = "99999999-9999-4999-8999-999999999999"
	for _, tc := range []struct {
		name, route, deployment string
		valid                   bool
	}{
		{"valid", testUUID, deployment, true},
		{"missing deployment", testUUID, "", false},
		{"entity ID as deployment", testUUID, "9007199254740993", false},
		{"uppercase deployment", testUUID, "ABCDEF99-9999-4999-8999-999999999999", false},
		{"missing route", "", deployment, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			body, err := proto.Marshal(&RegisterAck{RouteGeneration: tc.route, DeploymentId: tc.deployment})
			if err != nil {
				t.Fatal(err)
			}
			ack, err := DecodeRegisterAck(body)
			if (err == nil) != tc.valid {
				t.Fatalf("valid=%v, got %v", tc.valid, err)
			}
			if tc.valid && (ack.GetDeploymentId() != deployment || ack.GetRouteGeneration() != testUUID) {
				t.Fatal("deployment and route generation were not preserved independently")
			}
		})
	}
}
