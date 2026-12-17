import { render, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'

describe('FieldLabel', () => {
  it('only renders the required marker for required fields', () => {
    const { rerender } = render(<FieldLabel>普通字段</FieldLabel>)

    expect(screen.getByText('普通字段')).toBeInTheDocument()
    expect(screen.getByText('普通字段').querySelector('.field-required')).toBeNull()

    rerender(<FieldLabel required>必填字段</FieldLabel>)

    expect(screen.getByText('必填字段').querySelector('.field-required')).toHaveAttribute('aria-hidden', 'true')
  })
})
