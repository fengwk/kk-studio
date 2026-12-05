[6-host-rules]
Apply the host-provided project and user rules below. More specific project rules take precedence over user-level rules.
{{#rules}}<host_rule path="{{path}}">
{{content}}
</host_rule>
{{/rules}}
